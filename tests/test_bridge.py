import os
import asyncio
import gc
import time
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from proxy._aes import Cipher, algorithms, modes
from proxy.bridge import MsgSplitter, _SplitterBufferBudget, _bridge_tcp_reencrypt, bridge_ws_reencrypt
from proxy.network_debug import WsActivity, log_ws_flow
from proxy.utils import (
    PROTO_ABRIDGED_INT,
    PROTO_INTERMEDIATE_INT,
    PROTO_PADDED_INTERMEDIATE_INT,
)


def _relay_init() -> bytes:
    return os.urandom(64)


def _encryptor(relay_init: bytes):
    enc = Cipher(
        algorithms.AES(relay_init[8:40]), modes.CTR(relay_init[40:56])
    ).encryptor()
    enc.update(b'\x00' * 64)
    return enc


def _abridged(payload: bytes) -> bytes:
    words = len(payload) // 4
    if words < 0x7F:
        return bytes([words]) + payload
    return b'\x7f' + words.to_bytes(3, 'little') + payload


def _intermediate(payload: bytes) -> bytes:
    return len(payload).to_bytes(4, 'little') + payload


class MsgSplitterTest(unittest.TestCase):
    def test_whole_packet_can_pass_without_coalescing_storage(self):
        for proto, plain in (
            (PROTO_ABRIDGED_INT, _abridged(b'a' * 4)),
            (PROTO_ABRIDGED_INT, b'\xff' + _abridged(b'a' * 508)[1:]),
            (PROTO_INTERMEDIATE_INT, _intermediate(b'b' * 65532)),
            (PROTO_PADDED_INTERMEDIATE_INT, (0x80000007).to_bytes(4, 'little') + b'c' * 7),
        ):
            with self.subTest(proto=proto, size=len(plain)):
                budget = _SplitterBufferBudget(0)
                splitter = MsgSplitter(proto, budget=budget)
                cipher = b'x' * len(plain)
                result, = splitter.split(cipher, plain)
                self.assertIs(result, cipher)
                self.assertFalse(splitter._disabled)
                self.assertEqual(budget.used, 0)

    def test_whole_packet_fast_path_cannot_skip_a_pending_prefix(self):
        packet = _intermediate(b'body')
        prefix = _intermediate(packet)[:4]
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT)
        self.assertEqual(splitter.split(b'head', prefix), [])
        self.assertEqual(splitter.split(b'payload!', packet), [b'headpayload!'])
        cipher = b'next-one'
        self.assertIs(splitter.split(cipher, packet)[0], cipher)

    def test_only_the_trailing_partial_packet_uses_the_shared_budget(self):
        packet = _intermediate(b'abcd')
        plain = packet + packet + packet[:3]
        for limit in (5, 16):
            with self.subTest(limit=limit):
                budget = _SplitterBufferBudget(limit)
                splitter = MsgSplitter(PROTO_INTERMEDIATE_INT, budget=budget)
                first = splitter.split(b'first---second--abc', plain)
                if limit == 5:
                    self.assertEqual(first, [b'first---', b'second--', b'abc'])
                    self.assertTrue(splitter._disabled)
                    self.assertEqual(budget.used, 0)
                    self.assertEqual(splitter.flush(), [])
                else:
                    self.assertEqual(first, [b'first---', b'second--'])
                    self.assertEqual(budget.used, 6)
                    self.assertEqual(splitter.split(b'defgh', packet[3:]), [b'abcdefgh'])
                    self.assertEqual(budget.used, 0)

    def test_returned_packet_is_independent_of_reused_mutable_storage(self):
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT)
        cipher = bytearray(b'original')
        result, = splitter.split(cipher, _intermediate(b'abcd'))
        cipher[:] = b'modified'
        self.assertIsInstance(result, bytes)
        self.assertEqual(result, b'original')

    def test_fragment_completion_does_not_require_another_reservation(self):
        budget = _SplitterBufferBudget(16)
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT, budget=budget)
        packet = _intermediate(b'abcdefgh')
        self.assertEqual(splitter.split(b'head', packet[:4]), [])
        self.assertEqual(splitter.split(b'abcd', packet[4:8]), [])
        self.assertEqual(budget.used, budget.limit)
        self.assertEqual(splitter.split(b'efgh', packet[8:]), [b'headabcdefgh'])
        self.assertEqual(budget.used, 0)
        self.assertFalse(splitter._disabled)
        self.assertEqual(splitter.split(b'next', packet[:4]), [])
        self.assertEqual(splitter.flush(), [b'next'])
        self.assertEqual(budget.used, 0)

    def _split(self, proto_int, packets, chunk_sizes=None):
        relay_init = _relay_init()
        splitter = MsgSplitter(proto_int)
        enc = _encryptor(relay_init)
        plain = b''.join(packets)
        stream = enc.update(plain)

        chunks = []
        if chunk_sizes is None:
            chunks = [stream]
        else:
            offset = 0
            for size in chunk_sizes:
                chunks.append(stream[offset:offset + size])
                offset += size
            if offset < len(stream):
                chunks.append(stream[offset:])

        parts = []
        offset = 0
        for chunk in chunks:
            parts.extend(splitter.split(chunk, plain[offset:offset + len(chunk)]))
            offset += len(chunk)
        return splitter, stream, parts

    def test_abridged_stream_splits_into_packets(self):
        packets = [_abridged(b'a' * 4), _abridged(b'b' * 16), _abridged(b'c' * 40)]
        _, stream, parts = self._split(PROTO_ABRIDGED_INT, packets)
        self.assertEqual(len(parts), 3)
        self.assertEqual(b''.join(parts), stream)
        self.assertEqual([len(p) for p in parts], [5, 17, 41])

    def test_intermediate_stream_splits_into_packets(self):
        packets = [_intermediate(b'a' * 8), _intermediate(b'b' * 12)]
        _, stream, parts = self._split(PROTO_INTERMEDIATE_INT, packets)
        self.assertEqual(len(parts), 2)
        self.assertEqual(b''.join(parts), stream)

    def test_padded_intermediate_uses_intermediate_framing(self):
        packets = [_intermediate(b'z' * 20)]
        _, stream, parts = self._split(PROTO_PADDED_INTERMEDIATE_INT, packets)
        self.assertEqual(parts, [stream])

    def test_partial_packet_is_buffered_until_complete(self):
        packets = [_abridged(b'a' * 20)]
        _, stream, parts = self._split(
            PROTO_ABRIDGED_INT, packets, chunk_sizes=[1] * (len(packets[0]) - 1)
        )
        self.assertEqual(parts, [stream])

    def test_split_preserves_stream_across_arbitrary_chunking(self):
        packets = [_intermediate(bytes([i]) * 16) for i in range(8)]
        _, stream, parts = self._split(
            PROTO_INTERMEDIATE_INT, packets, chunk_sizes=[7, 3, 50, 11]
        )
        self.assertEqual(b''.join(parts), stream)
        self.assertEqual(len(parts), 8)

    def test_empty_chunk_yields_nothing(self):
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT)
        self.assertEqual(splitter.split(b'', b''), [])

    def test_zero_length_packet_disables_splitting(self):
        relay_init = _relay_init()
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT)
        enc = _encryptor(relay_init)
        plain = (0).to_bytes(4, 'little') + b'tail'
        stream = enc.update(plain)
        parts = splitter.split(stream, plain)
        self.assertEqual(parts, [stream])
        self.assertEqual(splitter.split(b'raw', b'raw'), [b'raw'])

    def test_flush_returns_buffered_tail_once(self):
        relay_init = _relay_init()
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT)
        enc = _encryptor(relay_init)
        plain = _intermediate(b'x' * 32)[:10]
        partial = enc.update(plain)
        self.assertEqual(splitter.split(partial, plain), [])
        self.assertEqual(splitter.flush(), [partial])
        self.assertEqual(splitter.flush(), [])

    def test_extended_and_quick_ack_headers_can_cross_chunk_boundaries(self):
        for proto, frame in ((PROTO_ABRIDGED_INT, _abridged),
                             (PROTO_INTERMEDIATE_INT, _intermediate),
                             (PROTO_PADDED_INTERMEDIATE_INT, _intermediate)):
            for size in (16, 512, 65536):
                packet = bytearray(frame(b'p' * size))
                packet[0 if proto == PROTO_ABRIDGED_INT else 3] |= 0x80
                packets = [bytes(packet), frame(b't' * 8)]
                for header_split in (1, 2, 3):
                    with self.subTest(proto=proto, size=size, header_split=header_split):
                        _, stream, parts = self._split(
                            proto, packets, chunk_sizes=[header_split, 1, 11, size - 8])
                        self.assertEqual(parts, [stream[:len(packet)], stream[len(packet):]])

    def test_giant_lengths_stream_without_retaining_the_declared_body(self):
        # A shared proxy secret authorizes only the proxy transport, not a
        # Telegram account. Its holder must not reserve 2 GiB in a splitter.
        for proto, header in (
            (PROTO_ABRIDGED_INT, b'\xff\xff\xff\xff'),
            (PROTO_INTERMEDIATE_INT, (0xfffffffc).to_bytes(4, 'little')),
            (PROTO_PADDED_INTERMEDIATE_INT, (0xffffffff).to_bytes(4, 'little')),
        ):
            for split_at in (1, 2, 3):
                with self.subTest(proto=proto, split_at=split_at):
                    budget = _SplitterBufferBudget(128 * 1024)
                    splitter = MsgSplitter(proto, budget=budget)
                    cipher = _encryptor(_relay_init())
                    emitted, supplied = [], []
                    for plain in (header[:split_at], header[split_at:],
                                  *(b'x' * 65536 for _ in range(32))):
                        chunk = cipher.update(plain)
                        supplied.append(chunk)
                        emitted.extend(splitter.split(chunk, plain))
                        if len(supplied) >= 2:
                            self.assertEqual(budget.used, 0)
                            self.assertFalse(splitter._cipher_buf)
                            self.assertFalse(splitter._plain_buf)
                    self.assertEqual(b''.join(emitted), b''.join(supplied))
                    self.assertTrue(splitter._disabled)
                    self.assertLessEqual(max(map(len, emitted)), splitter.STREAM_CHUNK)

    def test_large_valid_media_stream_and_following_packet_preserve_all_bytes(self):
        for proto, frame in ((PROTO_ABRIDGED_INT, _abridged),
                             (PROTO_INTERMEDIATE_INT, _intermediate),
                             (PROTO_PADDED_INTERMEDIATE_INT, _intermediate)):
            with self.subTest(proto=proto):
                packet = frame(b'm' * (2 * 1024 * 1024))
                splitter, stream, parts = self._split(
                    proto, [packet, frame(b'n' * 32)], [1, 2, 3, 65536, 65536])
                self.assertEqual(b''.join(parts), stream)
                self.assertLessEqual(max(map(len, parts)), splitter.STREAM_CHUNK)
                self.assertEqual(splitter._reserved, 0)
                self.assertFalse(splitter._cipher_buf)
                self.assertFalse(splitter._plain_buf)

    def test_one_mib_media_and_padded_transport_are_still_coalesced(self):
        for proto, frame in ((PROTO_ABRIDGED_INT, _abridged),
                             (PROTO_INTERMEDIATE_INT, _intermediate),
                             (PROTO_PADDED_INTERMEDIATE_INT, _intermediate)):
            with self.subTest(proto=proto):
                payload = b'm' * (1024 * 1024)
                if proto == PROTO_PADDED_INTERMEDIATE_INT:
                    payload += b'p' * 15
                packet = frame(payload)
                splitter, stream, parts = self._split(proto, [packet], [1, 2, 65536])
                self.assertEqual(parts, [stream])
                self.assertFalse(splitter._disabled)
                self.assertEqual(splitter._reserved, 0)

    def test_budget_exhaustion_streams_the_pending_prefix_and_new_chunk(self):
        budget = _SplitterBufferBudget(48)
        first, second = (MsgSplitter(PROTO_INTERMEDIATE_INT, budget=budget)
                         for _ in range(2))
        prefix = (100).to_bytes(4, 'little') + b'a' * 8
        other = (100).to_bytes(4, 'little') + b'b' * 4
        self.assertEqual(first.split(prefix, prefix), [])
        self.assertEqual(second.split(other, other), [])
        self.assertEqual(budget.used, 40)
        following = b'c' * 8
        self.assertEqual(b''.join(first.split(following, following)), prefix + following)
        self.assertEqual(budget.used, 16)
        self.assertTrue(first._disabled)
        self.assertFalse(first._cipher_buf)
        second.close()
        first.close()
        self.assertEqual(budget.used, 0)

    def test_budget_is_released_after_packet_flush_error_and_destruction(self):
        budget = _SplitterBufferBudget(128)
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT, budget=budget)
        packet = _intermediate(b'a' * 8)
        self.assertEqual(splitter.split(packet, packet), [packet])
        self.assertEqual(budget.used, 0)
        self.assertEqual(splitter.split(packet[:6], packet[:6]), [])
        self.assertEqual(budget.used, 12)
        self.assertEqual(splitter.flush(), [packet[:6]])
        self.assertEqual(budget.used, 0)
        self.assertEqual(splitter.split(packet[:6], packet[:6]), [])
        with self.assertRaises(ValueError):
            splitter.split(b'a', b'')
        self.assertEqual(budget.used, 0)
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT, budget=budget)
        with patch.object(MsgSplitter, '_next_packet_len', side_effect=RuntimeError('synthetic')):
            with self.assertRaises(RuntimeError):
                splitter.split(packet[:6], packet[:6])
        self.assertEqual(budget.used, 0)
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT, budget=budget)
        splitter.split(packet[:6], packet[:6])
        self.assertEqual(budget.used, 12)
        del splitter
        gc.collect()
        self.assertEqual(budget.used, 0)


class WsReencryptTest(unittest.IsolatedAsyncioTestCase):
    async def test_stalled_tcp_write_releases_both_ends(self):
        async def blocked():
            await asyncio.Future()

        cipher = SimpleNamespace(update=lambda data: data)
        ctx = SimpleNamespace(clt_dec=cipher, clt_enc=cipher, tg_dec=cipher, tg_enc=cipher)
        for mode in ('upload', 'download', 'ws_to_client'):
            with self.subTest(mode=mode), patch('proxy.raw_websocket.RELAY_WRITE_TIMEOUT', .025, create=True):
                local, remote = asyncio.StreamReader(), asyncio.StreamReader()
                writer = Mock(wait_closed=AsyncMock(), drain=AsyncMock(side_effect=blocked))
                upstream = Mock(wait_closed=AsyncMock(), drain=AsyncMock(side_effect=blocked))
                if mode == 'ws_to_client':
                    ws = SimpleNamespace(recv=AsyncMock(return_value=b'reply'), close=AsyncMock())
                    await asyncio.wait_for(bridge_ws_reencrypt(local, writer, ws, 'test', ctx), 1)
                    ws.close.assert_awaited_once()
                    writer.drain.assert_awaited_once()
                else:
                    (local if mode == 'upload' else remote).feed_data(b'payload')
                    await asyncio.wait_for(_bridge_tcp_reencrypt(
                        local, writer, remote, upstream, 'test', ctx), 1)
                    (upstream if mode == 'upload' else writer).drain.assert_awaited_once()
                    upstream.close.assert_called_once()
                writer.close.assert_called_once()

    async def test_cancelled_bridge_releases_its_partial_packet_budget(self):
        class Cipher:
            def update(self, data):
                return data

        budget = _SplitterBufferBudget(128)
        splitter = MsgSplitter(PROTO_INTERMEDIATE_INT, budget=budget)
        reader = asyncio.StreamReader()
        reader.feed_data(_intermediate(b'a' * 100)[:8])

        async def recv():
            await asyncio.Future()

        ws = SimpleNamespace(send=AsyncMock(), send_batch=AsyncMock(),
                             recv=recv, close=AsyncMock())
        writer = Mock(wait_closed=AsyncMock())
        ctx = SimpleNamespace(clt_dec=Cipher(), clt_enc=Cipher(),
                              tg_enc=Cipher(), tg_dec=Cipher())
        task = asyncio.create_task(bridge_ws_reencrypt(
            reader, writer, ws, 'owned-cancel-test', ctx, splitter=splitter))
        try:
            async with asyncio.timeout(1):
                while not budget.used:
                    await asyncio.sleep(.001)
            self.assertEqual(budget.used, 16)
            task.cancel()
            await asyncio.wait_for(asyncio.gather(task, return_exceptions=True), 1)
            self.assertEqual(budget.used, 0)
            self.assertFalse(splitter._cipher_buf)
            self.assertFalse(splitter._plain_buf)
            ws.close.assert_awaited_once()
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)

    async def test_relay_preserves_encrypted_packets_and_incomplete_tail(self):
        for proto, frame in ((PROTO_ABRIDGED_INT, _abridged),
                             (PROTO_INTERMEDIATE_INT, _intermediate),
                             (PROTO_PADDED_INTERMEDIATE_INT, _intermediate)):
            with self.subTest(proto=proto):
                packets = [frame(b'a' * 8), frame(b'b' * 16),
                           frame(b'c' * 70000), frame(b'd' * 32)[:7]]
                client_init, relay_init = _relay_init(), _relay_init()
                reader = asyncio.StreamReader()
                reader.feed_data(_encryptor(client_init).update(b''.join(packets)))
                reader.feed_eof()
                sent = []

                async def send(data):
                    sent.append(data)

                async def send_batch(parts):
                    sent.extend(parts)

                async def recv():
                    await asyncio.Future()

                ws = SimpleNamespace(send=send, send_batch=send_batch, recv=recv,
                                     close=AsyncMock())
                writer = Mock(wait_closed=AsyncMock())
                ctx = SimpleNamespace(clt_dec=_encryptor(client_init), tg_enc=_encryptor(relay_init))
                await asyncio.wait_for(bridge_ws_reencrypt(
                    reader, writer, ws, 'framing-test', ctx, splitter=MsgSplitter(proto)), 1)
                decoder = _encryptor(relay_init)
                self.assertEqual([decoder.update(part) for part in sent], packets)
                ws.close.assert_awaited_once()


class WsDiagnosticsTest(unittest.IsolatedAsyncioTestCase):
    async def test_flow_distinguishes_upstream_send_from_native_backpressure(self):
        class Cipher:
            def update(self, data):
                return data

        class Socket:
            def __init__(self):
                self.queue = asyncio.Queue()
                self.sending = asyncio.Event()
                self.release = asyncio.Event()
                self.sent = []

            async def send(self, data):
                self.sent.append(data)
                self.sending.set()
                await self.release.wait()

            async def recv(self):
                return await self.queue.get()

            async def close(self):
                pass

        class Writer:
            def __init__(self):
                self.data = bytearray()
                self.written = asyncio.Event()
                self.release = asyncio.Event()

            def write(self, data):
                self.data.extend(data)
                self.written.set()

            async def drain(self):
                await self.release.wait()

            def close(self):
                pass

            async def wait_closed(self):
                pass

        ws, writer = Socket(), Writer()
        reader = asyncio.StreamReader()
        ctx = SimpleNamespace(clt_dec=Cipher(), clt_enc=Cipher(), tg_dec=Cipher(), tg_enc=Cipher())
        with self.assertLogs('tg-mtproto-proxy', level='DEBUG') as captured:
            bridge = asyncio.create_task(bridge_ws_reencrypt(reader, writer, ws, 'owned-test', ctx, dc=203))
            try:
                reader.feed_data(b'private-native-payload')
                await asyncio.wait_for(ws.sending.wait(), 1)
                activity = next(item for item in WsActivity.active if item.label == 'owned-test')
                self.assertIsNotNone(activity.sending)
                self.assertEqual(activity.ws_up, 0)
                log_ws_flow(time.monotonic())
                # A reply arriving before send drain finishes must not create
                # a spurious wait for another response when drain resumes.
                await ws.queue.put(b'private-upstream-payload')
                await asyncio.wait_for(writer.written.wait(), 1)
                self.assertEqual(activity.ws_down, len(writer.data))
                self.assertEqual(activity.native_down, 0)
                self.assertIsNotNone(activity.writing_native)
                log_ws_flow(time.monotonic())
                ws.release.set()
                writer.release.set()
                for _ in range(100):
                    if activity.native_down and activity.ws_up:
                        break
                    await asyncio.sleep(.001)
                self.assertEqual(activity.native_down, len(writer.data))
                self.assertIsNone(activity.awaiting_rx)
                self.assertEqual(ws.sent, [b'private-native-payload'])
                self.assertEqual(bytes(writer.data), b'private-upstream-payload')
                reader.feed_eof()
                await asyncio.wait_for(bridge, 1)
            finally:
                bridge.cancel()
                await asyncio.gather(bridge, return_exceptions=True)
        self.assertFalse(WsActivity.active)
        output = '\n'.join(captured.output)
        self.assertIn('WS FLOW DC203', output)
        self.assertIn('WS END DC203', output)
        self.assertNotIn('private-', output)


if __name__ == '__main__':
    unittest.main()
