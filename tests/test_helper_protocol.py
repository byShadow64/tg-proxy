import asyncio
import datetime
import gc
import ipaddress
import socket
import ssl
import tempfile
import time
import unittest
import weakref
from contextlib import ExitStack
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

import websockets
from websockets.exceptions import ConnectionClosedError
from websockets.frames import Close

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa

from helper_server import (
    MAX_CONNECTIONS, MAX_CONNECTIONS_PER_IP, MAX_FRAME_SIZE, MAX_TOKEN_SIZE,
    MAX_REGISTERED_FRAME_SIZE, MAX_ROUTE_SIZE, STREAM_BUFFER_LIMIT, HelperServer, RelayMemory,
    _enable_tcp_keepalive, create_listener_servers, read_frame, route_catalog, write_frame,
)
from proxy.helper_conn import HelperBusy, HelperConnection


class HelperRelayBudgetTest(unittest.IsolatedAsyncioTestCase):
    async def test_server_avoids_copy_for_a_complete_read_and_keeps_following_header(self):
        class Reader(asyncio.StreamReader):
            async def read(self, n):
                self.last_chunk = await super().read(n)
                return self.last_chunk

        reader = Reader()
        for size in (STREAM_BUFFER_LIMIT, STREAM_BUFFER_LIMIT + 1, 0, 3):
            reader.feed_data(size.to_bytes(4, 'big') + b'a' * size)
        reader.feed_eof()
        for size in (STREAM_BUFFER_LIMIT, STREAM_BUFFER_LIMIT + 1, 0, 3):
            payload = await read_frame(reader, allow_idle=True)
            self.assertEqual(payload, b'a' * size)
            if 0 < size <= STREAM_BUFFER_LIMIT:
                self.assertIs(payload, reader.last_chunk)

    async def test_private_large_reply_is_one_frame_with_bounded_pending_writes(self):
        payload = b'X' * (3 * STREAM_BUFFER_LIMIT + 1)
        writer = Mock()
        queued = bytearray()
        delivered = bytearray()
        writer.write.side_effect = queued.extend

        async def drain():
            self.assertLessEqual(len(queued), STREAM_BUFFER_LIMIT + 4)
            delivered.extend(queued)
            queued.clear()

        writer.drain = drain
        await write_frame(writer, payload, 1)
        self.assertEqual(delivered, len(payload).to_bytes(4, 'big') + payload)
        writer.drain = asyncio.Event().wait
        with self.assertRaises(asyncio.TimeoutError):
            await write_frame(writer, payload, 0.02)
        self.assertLessEqual(len(queued), STREAM_BUFFER_LIMIT + 4)

    async def test_complete_helper_frame_reuses_read_bytes_and_preserves_next_header(self):
        class Reader(asyncio.StreamReader):
            async def read(self, n):
                self.last_chunk = await super().read(n)
                return self.last_chunk

        reader = Reader()
        connection = HelperConnection(reader, Mock(), 'route', 'localhost', 0)
        frames = [b'a' * 65536, b'b' * 65537, b'', b'end']
        for frame in frames:
            reader.feed_data(len(frame).to_bytes(4, 'big') + frame)
        reader.feed_eof()
        for frame in frames:
            received = await connection.recv()
            self.assertEqual(received, frame)
            self.assertIsInstance(received, bytes)
            if 0 < len(frame) <= 65536:
                self.assertTrue(received is reader.last_chunk)
        self.assertIsNone(await connection.recv())

    async def test_helper_upload_bounds_buffering_and_preserves_frame_order(self):
        queued = bytearray()
        delivered = bytearray()
        writer = Mock()
        writer.write.side_effect = queued.extend

        async def drain():
            self.assertLessEqual(len(queued), 65536 + 4)
            await asyncio.sleep(0)
            delivered.extend(queued)
            queued.clear()

        writer.drain = drain
        conn = HelperConnection(asyncio.StreamReader(), writer, 'route', 'localhost', 0)
        parts = [bytes(range(256)) * 4096, b'short', b'', b'z' * 65537]
        await asyncio.gather(*(conn.send(part) for part in parts))
        self.assertEqual(delivered, b''.join(len(p).to_bytes(4, 'big') + p for p in parts))

    async def test_stalled_or_cancelled_helper_upload_cannot_reuse_partial_frame(self):
        for cancel in (True, False):
            with self.subTest(cancel=cancel):
                writer = Mock()
                blocked = asyncio.Event()

                async def drain():
                    if writer.write.call_count == 2:
                        blocked.set()
                        await asyncio.Future()

                writer.drain = drain
                conn = HelperConnection(asyncio.StreamReader(), writer, 'route', 'localhost', 0)
                with patch('proxy.helper_conn.FRAME_TIMEOUT', 2 if cancel else 0.05):
                    task = asyncio.create_task(conn.send(b'x' * 200_000))
                    if cancel:
                        await asyncio.wait_for(blocked.wait(), 1)
                        task.cancel()
                    with self.assertRaises(asyncio.CancelledError if cancel else TimeoutError):
                        await asyncio.wait_for(task, 1)
                writer.transport.abort.assert_called_once_with()
                with self.assertRaises(ConnectionError):
                    await conn.send(b'new frame')
                self.assertEqual(writer.write.call_count, 2)

    async def test_declared_frame_is_admitted_before_any_body_read(self):
        memory = RelayMemory(16)
        reader = AsyncMock(spec=asyncio.StreamReader)
        reader.readexactly.side_effect = [b"\x00", b"\x00\x00\x10"]
        with memory.reservation() as active:
            active.reserve(1)
            with memory.reservation() as pending:
                with self.assertRaisesRegex(ValueError, "relay_memory_limit"):
                    await read_frame(reader, allow_idle=True, reserve=pending.reserve)
                reader.read.assert_not_awaited()
            self.assertEqual(memory.used, 1)
        self.assertEqual(memory.used, 0)

    async def test_full_pool_leaves_upload_headroom_and_recovers_on_release(self):
        memory = RelayMemory(96 * 1024 * 1024)
        # Fifteen WebSockets would fit in 96 MiB but leave too little for
        # even one complete 2 MiB upload. The fifteenth must be refused.
        with ExitStack() as pool:
            for _ in range(14):
                socket = pool.enter_context(memory.reservation())
                socket.reserve_websocket(MAX_REGISTERED_FRAME_SIZE)
            with memory.reservation() as extra, self.assertRaisesRegex(ValueError, "relay_memory_limit"):
                extra.reserve_websocket(MAX_REGISTERED_FRAME_SIZE)
            with memory.reservation() as active:
                await active.reserve_upload(MAX_REGISTERED_FRAME_SIZE)
                self.assertLessEqual(memory.used, memory.limit)
        self.assertEqual(memory.used, 0)
        with memory.reservation() as next_session:
            next_session.reserve_websocket(MAX_FRAME_SIZE)
        self.assertEqual(memory.used, 0)

    async def test_waiting_uploads_keep_fifo_order_and_cancel_without_spending_memory(self):
        memory = RelayMemory(12)
        ready = asyncio.Queue()
        release = asyncio.Event()

        async def send(size):
            with memory.reservation() as upload:
                await upload.reserve_upload(STREAM_BUFFER_LIMIT + size)
                ready.put_nowait(size)
                await release.wait()

        with memory.reservation() as other:
            other.reserve(9)
            first = asyncio.create_task(send(4))
            second = asyncio.create_task(send(3))
            last = asyncio.create_task(send(1))
            await asyncio.sleep(0)
            self.assertEqual(len(memory._waiting), 3)
            # A pre-reserved control message bypasses the larger transfers.
            with memory.reservation() as small:
                await small.reserve_upload(64)
            self.assertEqual(memory.used, 9)
            first.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await first
            self.assertTrue(ready.empty())
            self.assertEqual(len(memory._waiting), 2)
        self.assertEqual(await asyncio.wait_for(ready.get(), 1), 3)
        self.assertEqual(await asyncio.wait_for(ready.get(), 1), 1)
        self.assertEqual(memory.used, memory.limit)
        release.set()
        await asyncio.gather(second, last)
        self.assertFalse(memory._waiting)
        self.assertEqual(memory.used, 0)

    async def test_upload_pressure_has_a_deadline_before_reading_any_payload(self):
        memory = RelayMemory(3)
        reader = AsyncMock(spec=asyncio.StreamReader)
        header = (STREAM_BUFFER_LIMIT + 1).to_bytes(4, 'big')
        reader.readexactly.side_effect = [header[:1], header[1:]]
        with memory.reservation() as other, memory.reservation() as upload:
            other.reserve(3)
            with patch('helper_server.UPLOAD_MEMORY_TIMEOUT', 0.02), \
                    self.assertRaisesRegex(ValueError, "relay_memory_limit"):
                await read_frame(reader, allow_idle=True, reserve=upload.reserve_upload)
            reader.read.assert_not_awaited()
            self.assertFalse(memory._waiting)
            self.assertEqual(memory.used, 3)
        self.assertEqual(memory.used, 0)

    async def test_stalled_websocket_upload_aborts_and_releases_budget(self):
        helper = HelperServer("a" * 64)
        reader = asyncio.StreamReader()
        reader.feed_data(b"\x00\x00\x00\x02ok")
        upstream = AsyncMock()
        upstream.subprotocol = "binary"
        upstream.transport = Mock()
        blocked = asyncio.Event()

        async def send(_):
            await blocked.wait()

        async def receive():
            await blocked.wait()
            yield b""

        upstream.send.side_effect = send
        upstream.__aiter__.side_effect = receive
        context = AsyncMock()
        context.__aenter__.return_value = upstream
        with patch("helper_server._telegram_connect", return_value=context), patch("helper_server.FRAME_TIMEOUT", 0.02):
            with self.assertRaises(asyncio.TimeoutError):
                await asyncio.wait_for(helper._relay(reader, Mock(), "kws2.web.telegram.org"), 1)
        upstream.send.assert_awaited_once_with(b"ok")
        upstream.transport.abort.assert_called_once_with()
        self.assertEqual(helper._relay_memory.used, 0)

    async def test_registered_mode_preserves_websocket_message_type(self):
        helper = HelperServer("a" * 64, registry_authorizer=AsyncMock())
        upstream = AsyncMock()
        upstream.subprotocol = "binary"
        upstream.transport = Mock(get_extra_info=Mock(return_value=None))

        async def receive(*, decode=True):
            return "text" if decode else b"text"

        upstream.recv.side_effect = receive
        context = AsyncMock()
        context.__aenter__.return_value = upstream
        writer = Mock()
        with patch("helper_server._telegram_connect", return_value=context):
            with self.assertRaisesRegex(ValueError, "unexpected_text_frame"):
                await asyncio.wait_for(helper._relay(asyncio.StreamReader(), writer,
                    "kws2.web.telegram.org", registry_device="synthetic-device"), 1)
        writer.write.assert_not_called()
        self.assertEqual(helper._relay_memory.used, 0)

    async def test_idle_download_releases_message_and_chunk_views_before_next_receive(self):
        # bytes itself cannot be weak-referenced. Track an object owned only by
        # the message, plus any views handed to the writer without copying.
        class Payload(bytes):
            pass

        class Marker:
            pass

        large = STREAM_BUFFER_LIMIT + 11
        device = "synthetic-device"
        for secure, registered, size in ((False, None, large), (True, None, large),
                                          (True, device, 3), (True, device, large)):
            with self.subTest(secure=secure, registered=registered, size=size):
                idle = asyncio.Event()
                owners, views, lengths = [], [], []

                class Upstream:
                    subprotocol = "binary"
                    transport = Mock(get_extra_info=Mock(return_value=None))

                    def __aiter__(self):
                        return self

                    async def recv(self):
                        if owners:
                            idle.set()
                            await asyncio.Future()
                        data = Payload(size)
                        data.marker = Marker()
                        owners.append(weakref.ref(data.marker))
                        return data

                    __anext__ = recv

                def write(data):
                    lengths.append(len(data))
                    if isinstance(data, memoryview):
                        views.append(weakref.ref(data))

                writer = SimpleNamespace(write=write, drain=AsyncMock())
                authorizer = AsyncMock()
                helper = HelperServer("a" * 64, registry_authorizer=authorizer)
                context = AsyncMock()
                context.__aenter__.return_value = Upstream()
                with patch("helper_server._telegram_connect", return_value=context):
                    task = asyncio.create_task(helper._relay(asyncio.StreamReader(), writer,
                        "kws2.web.telegram.org", secure=secure, registry_device=registered))
                    try:
                        await asyncio.wait_for(idle.wait(), 1)
                        gc.collect()
                        self.assertTrue(all(ref() is None for ref in owners + views))
                        chunks = [STREAM_BUFFER_LIMIT, 11] if size == large else [size]
                        body = ([n for chunk in chunks for n in (4, chunk)] if registered
                                else [4, *chunks])
                        expected = ([4, 2] if secure else []) + body
                        self.assertEqual(lengths, expected)
                        self.assertEqual(writer.drain.await_count, int(secure) + len(chunks))
                        self.assertEqual(len(views), 2 if size == large else 0)
                        self.assertEqual(authorizer.throttle.await_count, len(views) if registered else 0)
                        self.assertEqual(authorizer.throttle_message.await_count, int(size == 3))
                    finally:
                        task.cancel()
                        await asyncio.gather(task, return_exceptions=True)
                self.assertEqual(helper._relay_memory.used, 0)

    async def test_abnormal_websocket_close_records_direction_and_codes_without_peer_text(self):
        remote_close = Close(1008, "synthetic remote detail")
        cases = (
            (ConnectionClosedError(remote_close, remote_close, True),
             "initiator=upstream local_close=1008 remote_close=1008 category=abnormal_close"),
            (ConnectionClosedError(None, Close(1009, "synthetic local detail")),
             "initiator=helper local_close=1009 remote_close=None category=abnormal_close"),
            (ConnectionClosedError(None, None),
             "initiator=unknown local_close=None remote_close=None category=no_close_frame"),
        )
        for error, expected in cases:
            with self.subTest(expected=expected):
                upstream = AsyncMock()
                upstream.subprotocol = "binary"
                upstream.transport = Mock(get_extra_info=Mock(return_value=None))
                upstream.recv.side_effect = error
                context = AsyncMock()
                context.__aenter__.return_value = upstream
                helper = HelperServer("a" * 64, registry_authorizer=AsyncMock())
                with patch("helper_server._telegram_connect", return_value=context), \
                        self.assertLogs("tg-helper", level="WARNING") as logged:
                    await asyncio.wait_for(helper._relay(asyncio.StreamReader(), Mock(),
                        "kws2.web.telegram.org", registry_device="synthetic-device"), 1)
                self.assertEqual(logged.output, [
                    "WARNING:tg-helper:Relay failed (ConnectionClosedError) "
                    f"direction=upstream_to_client {expected}",
                ])


def _make_certificate(directory: Path, common_name="helper-test"):
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, common_name)]))
        .issuer_name(x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, common_name)]))
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(minutes=1))
        .not_valid_after(now + datetime.timedelta(days=1))
        .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
        .sign(key, hashes.SHA256())
    )
    cert_path = directory / "server.crt"
    key_path = directory / "server.key"
    cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    key_path.write_bytes(key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.TraditionalOpenSSL,
        serialization.NoEncryption(),
    ))
    fingerprint = cert.fingerprint(hashes.SHA256()).hex()
    return cert_path, key_path, fingerprint


class HelperProtocolTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.cert, self.key, self.fingerprint = _make_certificate(Path(self.temp.name))
        self.server_context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.server_context.load_cert_chain(self.cert, self.key)
        self.helper = HelperServer("a" * 64)
        self.relay_domains = []
        self.relay_started = asyncio.Event()

        async def fake_relay(reader, writer, domain, *, secure=False):
            self.relay_domains.append(domain)
            self.relay_started.set()
            if secure:
                from helper_server import write_frame
                await write_frame(writer, b"OK", 1)
            await reader.read()

        self.helper._relay = fake_relay
        self.server = await asyncio.start_server(
            lambda r, w: self.helper.handle(r, w, secure=True), "127.0.0.1", 0,
            ssl=self.server_context,
        )
        self.port = self.server.sockets[0].getsockname()[1]

    async def asyncTearDown(self):
        self.server.close()
        await self.server.wait_closed()
        await self.helper.close_clients()
        self.temp.cleanup()

    async def test_valid_token_and_certificate_pin_are_accepted(self):
        connection = await HelperConnection.connect_v2(
            "127.0.0.1", self.port, self.fingerprint, "a" * 64,
            "kws2.web.telegram.org",
        )
        await asyncio.wait_for(self.relay_started.wait(), 1)
        self.assertEqual(self.relay_domains, ["kws2.web.telegram.org"])
        await connection.close()

    async def test_real_websocket_requires_binary_protocol_and_relays_frames(self):
        self.helper._relay = HelperServer._relay.__get__(self.helper, HelperServer)

        async def echo(upstream):
            async for message in upstream:
                await upstream.send(message)

        upstream = await websockets.serve(
            echo, "127.0.0.1", 0, ssl=self.server_context,
            subprotocols=["binary"], origins=["https://web.telegram.org"],
            compression=None,
        )
        port = upstream.sockets[0].getsockname()[1]
        real_connect = websockets.connect
        trust = ssl.create_default_context(cafile=str(self.cert))
        trust.check_hostname = False

        def local_upstream(uri, **kwargs):
            self.assertIsNone(kwargs["ping_interval"])
            kwargs["ssl"] = trust
            return real_connect(f"wss://127.0.0.1:{port}/apiws", **kwargs)

        connection = None
        try:
            with patch("helper_server.websockets.connect", side_effect=local_upstream), \
                    patch("helper_server._enable_tcp_keepalive",
                          wraps=_enable_tcp_keepalive) as configure_keepalive:
                connection = await HelperConnection.connect_v2(
                    "127.0.0.1", self.port, self.fingerprint, "a" * 64,
                    "kws2.web.telegram.org",
                )
                self.assertEqual(configure_keepalive.call_count, 2)
                incoming, outgoing = (call.args[0] for call in configure_keepalive.call_args_list)
                self.assertIs(incoming, next(iter(self.helper._writers)).transport)
                self.assertIsNot(incoming, outgoing)
                for transport in (incoming, outgoing):
                    sock = transport.get_extra_info("socket")
                    self.assertEqual(sock.getsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE), 1)
                frames = [b"first-frame", bytes(range(256)) * 128, b""]
                for frame in frames:
                    await connection.send(frame)
                    self.assertEqual(await asyncio.wait_for(connection.recv(), 2), frame)
        finally:
            if connection is not None:
                await connection.close()
            upstream.close()
            await upstream.wait_closed()

    async def test_helper_close_aborts_when_tls_shutdown_stalls_or_is_cancelled(self):
        for cancel in (True, False):
            with self.subTest(cancel=cancel):
                started = asyncio.Event()

                async def wait_closed():
                    started.set()
                    await asyncio.Future()

                writer = Mock(wait_closed=wait_closed)
                conn = HelperConnection(asyncio.StreamReader(), writer, 'route', 'localhost', 0)
                with patch('proxy.helper_conn.CLOSE_TIMEOUT', .05, create=True):
                    task = asyncio.create_task(conn.close())
                    await asyncio.wait_for(started.wait(), 1)
                    if cancel:
                        task.cancel()
                        with self.assertRaises(asyncio.CancelledError):
                            await task
                    else:
                        await asyncio.wait_for(task, 1)
                writer.transport.abort.assert_called_once()

    async def test_transport_is_closed_even_after_recv_observes_eof(self):
        async def close_peer(reader, writer):
            writer.close()
            await writer.wait_closed()

        server = await asyncio.start_server(close_peer, "127.0.0.1", 0)
        reader, writer = await asyncio.open_connection(
            "127.0.0.1", server.sockets[0].getsockname()[1])
        connection = HelperConnection(reader, writer, "kws2.web.telegram.org", "127.0.0.1", 0)
        try:
            self.assertIsNone(await connection.recv())
            await connection.close()
            self.assertTrue(writer.is_closing())
        finally:
            writer.close()
            server.close()
            await server.wait_closed()

    async def test_download_only_stream_survives_idle_upload_and_quiet_reply_header(self):
        self.helper._relay = HelperServer._relay.__get__(self.helper, HelperServer)
        finished = asyncio.Event()

        async def download(upstream):
            # Each pause exceeds the shortened progress deadline. No upload is
            # sent at all, while complete download frames keep arriving.
            for index in range(4):
                await asyncio.sleep(0.06)
                await upstream.send(bytes([index]))
            await finished.wait()

        upstream = await websockets.serve(download, "127.0.0.1", 0, ssl=self.server_context,
            subprotocols=["binary"], origins=["https://web.telegram.org"], compression=None)
        port = upstream.sockets[0].getsockname()[1]
        real_connect = websockets.connect
        trust = ssl.create_default_context(cafile=str(self.cert))
        trust.check_hostname = False

        def local_upstream(uri, **kwargs):
            return real_connect(f"wss://127.0.0.1:{port}/apiws", ssl=trust, **kwargs)

        connection = None
        try:
            with patch("helper_server.websockets.connect", side_effect=local_upstream), \
                    patch("helper_server.FRAME_TIMEOUT", 0.025), patch("proxy.helper_conn.FRAME_TIMEOUT", 0.025):
                connection = await HelperConnection.connect_v2(
                    "127.0.0.1", self.port, self.fingerprint, "a" * 64, "kws2.web.telegram.org")
                for index in range(4):
                    self.assertEqual(await asyncio.wait_for(connection.recv(), 1), bytes([index]))
        finally:
            finished.set()
            if connection is not None:
                await connection.close()
            upstream.close()
            await upstream.wait_closed()

    async def test_started_data_header_and_body_still_have_progress_deadlines(self):
        for supplied in (b"\0", (3).to_bytes(4, "big") + b"x"):
            with self.subTest(supplied=supplied):
                reader = asyncio.StreamReader()
                reader.feed_data(supplied)
                with self.assertRaises(asyncio.TimeoutError):
                    await read_frame(reader, 0.02, allow_idle=True)
                reader = asyncio.StreamReader()
                reader.feed_data(supplied)
                connection = HelperConnection(reader, Mock(), "route", "localhost", 0)
                with self.assertRaises(asyncio.TimeoutError):
                    await connection._read_frame(0.02, allow_idle=True)

    async def test_authentication_header_keeps_strict_deadline_without_first_byte(self):
        with self.assertRaises(asyncio.TimeoutError):
            await read_frame(asyncio.StreamReader(), 0.02)
        connection = HelperConnection(asyncio.StreamReader(), Mock(), "route", "localhost", 0)
        with self.assertRaises(asyncio.TimeoutError):
            await connection._read_frame(0.02)

    async def test_data_progress_in_small_chunks_resets_stall_deadline(self):
        loop = asyncio.get_running_loop()
        clock, timeout = [loop.time()], 0.04
        idle_started, reading = asyncio.Event(), asyncio.Queue()
        budgets = []
        real_wait_for = asyncio.wait_for

        class ObservedReader(asyncio.StreamReader):
            async def readexactly(self, size):
                if size == 1:
                    idle_started.set()
                return await super().readexactly(size)

            async def read(self, size):
                reading.put_nowait(size)
                return await super().read(size)

        async def bounded_read(awaitable, timeout):
            budgets.append(timeout)
            return await real_wait_for(awaitable, timeout)

        async def until(predicate):
            # The watchdog uses wall time even while the isolated loop clock
            # is controlled, so a broken reader cannot hang this fixture.
            deadline = time.monotonic() + 1
            while not predicate():
                if time.monotonic() >= deadline:
                    self.fail("Frame reader did not reach the next progress boundary")
                await asyncio.sleep(0)

        reader = ObservedReader()
        with patch.object(loop, "time", side_effect=lambda: clock[0]), \
                patch("helper_server.asyncio.wait_for", side_effect=bounded_read):
            task = asyncio.create_task(read_frame(reader, timeout, allow_idle=True))
            try:
                await until(idle_started.is_set)
                clock[0] += 0.06  # Quiet before the first header byte is allowed.
                await asyncio.sleep(0)
                self.assertFalse(task.done())
                reader.feed_data((4).to_bytes(4, "big"))
                body_started = clock[0]
                for value in (b"a", b"b", b"c", b"d"):
                    await until(lambda: not reading.empty() or task.done())
                    self.assertFalse(task.done(), "Frame expired despite ongoing progress")
                    reading.get_nowait()
                    clock[0] += 0.025  # Each gap is below 40 ms, total is above it.
                    reader.feed_data(value)
                    await asyncio.sleep(0)
                await until(task.done)
                self.assertEqual(task.result(), b"abcd")
                self.assertGreater(clock[0] - body_started, timeout)
                self.assertGreaterEqual(len(budgets), 5)
                self.assertTrue(all(budget == timeout for budget in budgets), budgets)
            finally:
                if not task.done():
                    task.cancel()
                    with self.assertRaises(asyncio.CancelledError):
                        await task
                elif not task.cancelled():
                    task.exception()  # Retrieve a failing fixture task before leaving its clock.

    async def test_idle_data_wait_is_cancellable(self):
        task = asyncio.create_task(read_frame(asyncio.StreamReader(), 0.02, allow_idle=True))
        await asyncio.sleep(0.04)
        self.assertFalse(task.done())
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task

    async def test_refusal_precedes_delayed_route_and_preserves_tls_close(self):
        trust = ssl.create_default_context(cafile=str(self.cert))
        trust.check_hostname = False
        reader, writer = await asyncio.open_connection("127.0.0.1", self.port, ssl=trust)
        try:
            writer.write((64).to_bytes(4, "big") + b"b" * 64)
            await writer.drain()
            self.assertEqual(b"NO", await read_frame(reader, 1, max_size=2))
            # Even a route still in flight on denial must not reset TLS.
            writer.write((3).to_bytes(4, "big") + b"bad")
            await writer.drain()
            self.assertEqual(b"", await asyncio.wait_for(reader.read(1), 1))
            self.assertFalse(self.relay_domains)
        finally:
            writer.close()
            await writer.wait_closed()

    async def test_wrong_token_is_rejected(self):
        with self.assertRaises(PermissionError):
            await HelperConnection.connect_v2(
                "127.0.0.1", self.port, self.fingerprint, "b" * 64,
                "kws2.web.telegram.org",
            )
        self.assertFalse(self.relay_domains)

    async def test_oversized_unauthenticated_token_is_rejected_without_body(self):
        trust = ssl.create_default_context(cafile=str(self.cert))
        trust.check_hostname = False
        reader, writer = await asyncio.open_connection(
            '127.0.0.1', self.port, ssl=trust)
        try:
            # No body follows: the old server waited for up to 16 MiB before
            # deciding that this unauthenticated token was invalid.
            writer.write((MAX_TOKEN_SIZE + 1).to_bytes(4, 'big'))
            await writer.drain()
            self.assertEqual(await asyncio.wait_for(reader.read(), 1), b'')
            self.assertFalse(self.relay_domains)
        finally:
            writer.close()
            await writer.wait_closed()

    async def test_oversized_route_is_rejected_without_body_after_authentication(self):
        trust = ssl.create_default_context(cafile=str(self.cert))
        trust.check_hostname = False
        reader, writer = await asyncio.open_connection(
            '127.0.0.1', self.port, ssl=trust)
        try:
            writer.write((64).to_bytes(4, 'big') + b'a' * 64
                         + (MAX_ROUTE_SIZE + 1).to_bytes(4, 'big'))
            await writer.drain()
            self.assertEqual(await asyncio.wait_for(reader.read(), 1), b'')
            self.assertFalse(self.relay_domains)
        finally:
            writer.close()
            await writer.wait_closed()

    async def test_listener_uses_small_buffer_before_authentication(self):
        args = SimpleNamespace(bind='127.0.0.1', secure_port=8444,
                               legacy_port=8443, allow_legacy=True)
        with patch('helper_server.asyncio.start_server', AsyncMock()) as start:
            await create_listener_servers(self.helper, args, self.server_context)
        self.assertEqual(start.await_count, 2)
        self.assertEqual([call.kwargs['limit'] for call in start.await_args_list],
                         [STREAM_BUFFER_LIMIT] * 2)
        self.assertLessEqual(STREAM_BUFFER_LIMIT, 65536)

    async def test_failed_legacy_bind_rolls_back_tls_listener(self):
        occupied = await asyncio.start_server(lambda r, w: w.close(), '127.0.0.1', 0)
        args = SimpleNamespace(bind='127.0.0.1', secure_port=0,
                               legacy_port=occupied.sockets[0].getsockname()[1], allow_legacy=True)
        real_start = asyncio.start_server
        created, ports = [], []

        async def tracked_start(*positional, **kwargs):
            server = await real_start(*positional, **kwargs)
            created.append(server)
            ports.append(server.sockets[0].getsockname()[1])
            return server

        try:
            with patch('helper_server.asyncio.start_server', tracked_start):
                with self.assertRaises(OSError):
                    await create_listener_servers(self.helper, args, self.server_context)
            self.assertEqual(len(created), 1)
            self.assertFalse(created[0].is_serving())
            self.assertFalse(created[0].sockets)
            # Actual bind proves the first listener no longer owns its port.
            rebound = await real_start(lambda r, w: w.close(), '127.0.0.1', ports[0])
            rebound.close()
            await rebound.wait_closed()
        finally:
            occupied.close()
            for server in created:
                server.close()
            await asyncio.gather(occupied.wait_closed(), *(s.wait_closed() for s in created))

    async def test_cancelled_second_listener_creation_rolls_back_first(self):
        first = Mock(close=Mock(), wait_closed=AsyncMock())
        entered = asyncio.Event()

        async def start(*args, **kwargs):
            if args[2] == 8444:
                return first
            entered.set()
            await asyncio.Future()

        args = SimpleNamespace(bind='127.0.0.1', secure_port=8444,
                               legacy_port=8443, allow_legacy=True)
        with patch('helper_server.asyncio.start_server', start):
            task = asyncio.create_task(create_listener_servers(self.helper, args, self.server_context))
            await asyncio.wait_for(entered.wait(), 1)
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task
        first.close.assert_called_once()
        first.wait_closed.assert_awaited_once()

    async def test_stalled_tls_close_keeps_slot_until_bounded_abort(self):
        reader = asyncio.StreamReader()
        reader.feed_data((MAX_TOKEN_SIZE + 1).to_bytes(4, 'big'))
        closing = asyncio.Event()

        async def stalled_close():
            closing.set()
            await asyncio.Future()

        writer = Mock(wait_closed=AsyncMock(side_effect=stalled_close))
        writer.get_extra_info.return_value = ('192.0.2.1', 12345)
        helper = HelperServer('a' * 64)
        with patch('helper_server.CLOSE_TIMEOUT', 0.05):
            task = asyncio.create_task(helper.handle(reader, writer, secure=True))
            await asyncio.wait_for(closing.wait(), 1)
            self.assertEqual(helper._active, 1)
            self.assertIn(writer, helper._writers)
            await asyncio.wait_for(task, 1)
        self.assertEqual(helper._active, 0)
        self.assertFalse(helper._writers)
        writer.transport.abort.assert_called_once()

    async def test_registry_rejections_are_rate_limited_and_do_not_log_peer_data(self):
        self.helper._registry_authorizer = Mock()
        self.helper._registry_authorizer.acquire.side_effect = [
            ValueError("quota"), ValueError("quota"), ValueError("expired"),
            OSError("private details"), ValueError("quota"),
        ]
        clock = Mock()
        clock.monotonic.side_effect = [0, 5, 6, 8, 60]
        with patch("helper_server.time", clock), self.assertLogs("tg-helper", level="WARNING") as logged:
            for _ in range(5):
                with self.assertRaises(PermissionError):
                    await HelperConnection.connect_v2("127.0.0.1", self.port, self.fingerprint,
                                                      "TGL1.synthetic", "kws2.web.telegram.org")
        self.assertEqual([record.getMessage() for record in logged.records], [
            "Helper rejected request category=registered_quota suppressed=0",
            "Helper rejected request category=lease_or_config_expired suppressed=0",
            "Helper rejected request category=registry_denied suppressed=0",
            "Helper rejected request category=registered_quota suppressed=1",
        ])
        self.assertFalse(self.relay_domains)

    async def test_memory_refusal_is_logged_without_opening_an_upstream(self):
        self.helper._relay = HelperServer._relay.__get__(self.helper, HelperServer)
        self.helper._relay_memory.limit = 0
        with patch("helper_server._telegram_connect") as connect, self.assertLogs("tg-helper") as logged:
            with self.assertRaises(HelperBusy):
                await HelperConnection.connect_v2("127.0.0.1", self.port, self.fingerprint,
                                                  "a" * 64, "kws2.web.telegram.org")
            # The client may read BZ while the server is still draining its
            # reply. Keep both observers installed until the handler finishes.
            handlers = tuple(self.helper._tasks)
            if handlers:
                await asyncio.wait_for(asyncio.gather(*handlers), 5)
        connect.assert_not_called()
        self.assertEqual([record.getMessage() for record in logged.records], [
            "Helper rejected request category=relay_memory_limit suppressed=0",
        ])
        self.assertEqual(self.helper._relay_memory.used, 0)

    async def test_busy_handshake_preserves_live_tls_relay_and_recovers(self):
        self.helper._relay = HelperServer._relay.__get__(self.helper, HelperServer)
        self.helper._relay_memory.limit = 96 * 1024 * 1024

        async def echo(upstream):
            async for message in upstream:
                await upstream.send(message)

        async def connect():
            return await HelperConnection.connect_v2(
                "127.0.0.1", self.port, self.fingerprint, "a" * 64, "kws2.web.telegram.org")

        async def wait_empty():
            while self.helper._relay_memory.used:
                await asyncio.sleep(0.01)

        real_connect = websockets.connect
        trust = ssl.create_default_context(cafile=str(self.cert))
        trust.check_hostname = False
        async with websockets.serve(echo, "127.0.0.1", 0, ssl=self.server_context,
                                    subprotocols=["binary"], compression=None) as server:
            port = server.sockets[0].getsockname()[1]

            def upstream(uri, **kwargs):
                return real_connect(f"wss://127.0.0.1:{port}/apiws", ssl=trust, **kwargs)

            with patch("helper_server.websockets.connect", side_effect=upstream) as dial:
                connection = await connect()
                try:
                    before = self.helper._relay_memory.used
                    with self.assertRaises(HelperBusy):
                        await connect()
                    self.assertEqual(self.helper._relay_memory.used, before)
                    self.assertEqual(dial.call_count, 1)
                    payload = b'X' * (3 * STREAM_BUFFER_LIMIT + 1)
                    await connection.send(payload)
                    self.assertEqual(await asyncio.wait_for(connection.recv(), 3), payload)
                finally:
                    await connection.close()
                await asyncio.wait_for(wait_empty(), 3)
                connection = await connect()
                await connection.close()
                await asyncio.wait_for(wait_empty(), 3)
                self.assertEqual(dial.call_count, 2)

    async def test_rejected_client_does_not_wait_for_tls_shutdown(self):
        helper = HelperServer('a' * 64)
        helper._active = MAX_CONNECTIONS
        writer = Mock(wait_closed=AsyncMock())
        writer.get_extra_info.return_value = ('192.0.2.1', 12345)
        with self.assertLogs("tg-helper", level="WARNING") as logged:
            await helper.handle(asyncio.StreamReader(), writer, secure=True)
        self.assertEqual([record.getMessage() for record in logged.records], [
            "Helper rejected request category=global_limit suppressed=0",
        ])
        writer.wait_closed.assert_not_awaited()
        writer.transport.abort.assert_called_once()

    async def test_wrong_route_is_rejected(self):
        with self.assertRaises(PermissionError):
            await HelperConnection.connect_v2(
                "127.0.0.1", self.port, self.fingerprint, "a" * 64,
                "zws2-1.web.telegram.org",
            )
        self.assertFalse(self.relay_domains)

    async def test_wrong_fingerprint_fails_before_authentication_and_no_downgrade(self):
        with self.assertRaises(ssl.SSLError):
            await HelperConnection.connect_v2(
                "127.0.0.1", self.port, "0" * 64, "a" * 64,
                "kws2.web.telegram.org",
            )
        self.assertFalse(self.relay_domains)

    async def test_route_catalog_comes_from_upstream_ws_routes(self):
        self.assertIn("kws2.web.telegram.org", route_catalog())
        self.assertIn("kws4-1.web.telegram.org", route_catalog())
        self.assertNotIn("attacker.example", route_catalog())
        self.assertNotIn("zws2-1.web.telegram.org", route_catalog())

    async def test_frame_over_16_mib_is_rejected(self):
        reader = asyncio.StreamReader()
        reader.feed_data((MAX_FRAME_SIZE + 1).to_bytes(4, "big"))
        with self.assertRaisesRegex(ValueError, "frame_too_large"):
            await read_frame(reader)

    async def test_connection_limits_are_enforced_per_ip_and_globally(self):
        helper = HelperServer("x" * 64)
        self.assertTrue(all(helper._admit("192.0.2.1")
                            for _ in range(MAX_CONNECTIONS_PER_IP)))
        self.assertFalse(helper._admit("192.0.2.1"))
        for _ in range(MAX_CONNECTIONS_PER_IP):
            helper._release("192.0.2.1")
        self.assertTrue(all(helper._admit(str(ipaddress.ip_address(i + 1)))
                            for i in range(MAX_CONNECTIONS)))
        self.assertFalse(helper._admit("198.51.100.1"))

    async def test_legacy_listener_is_opt_in(self):
        def unused_port():
            sock = __import__("socket").socket()
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
            sock.close()
            return port

        secure_port, legacy_port = unused_port(), unused_port()
        while legacy_port == secure_port:
            legacy_port = unused_port()
        args = SimpleNamespace(bind="127.0.0.1", secure_port=secure_port,
                               legacy_port=legacy_port, allow_legacy=False)
        servers = await create_listener_servers(self.helper, args, self.server_context)
        self.assertEqual(len(servers), 1)
        for server in servers:
            server.close()
        await asyncio.gather(*(server.wait_closed() for server in servers))

        args.allow_legacy = True
        servers = await create_listener_servers(self.helper, args, self.server_context)
        self.assertEqual(len(servers), 2)
        actual_legacy_port = servers[1].sockets[0].getsockname()[1]
        legacy = await HelperConnection.connect_legacy(
            "127.0.0.1", actual_legacy_port, "zws2-1.web.telegram.org")
        await asyncio.wait_for(self.relay_started.wait(), 1)
        self.assertEqual(self.relay_domains, ["zws2-1.web.telegram.org"])
        sock = next(iter(self.helper._writers)).get_extra_info("socket")
        self.assertEqual(sock.getsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE), 1)
        await legacy.close()
        for server in servers:
            server.close()
        await asyncio.gather(*(server.wait_closed() for server in servers))


if __name__ == "__main__":
    unittest.main()
