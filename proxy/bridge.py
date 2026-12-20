import asyncio
import logging
import struct
import threading
import time

from typing import Dict, List, Optional, Tuple
from urllib.parse import urlencode

from .utils import *
from .stats import stats
from .balancer import balancer
from .config import proxy_config
from .route_policy import require_telegram_ip
from .raw_websocket import RawWebSocket, drain_relay, enable_tcp_keepalive
from .pool import CfWebSocketBackoff, cf_worker_pool
from .network_debug import WsActivity
from .cf_h2 import bridge_h2


log = logging.getLogger('tg-mtproto-proxy')
_st_I_le = struct.Struct('<I')

TCP_BACKOFF_INITIAL = 30.0
TCP_BACKOFF_MAX = 120.0
CF_FALLBACK_TIMEOUT = 12.0
CF_WS_ATTEMPT_TIMEOUT = 3.0
TCP_SETUP_TIMEOUT = 10.0
TCP_CLOSE_TIMEOUT = 1.0
TCP_READY_SLOTS = 4
_cf_backoff = CfWebSocketBackoff(30.0)


class _TcpEndpoint:
    """One cold probe, then bounded parallel setup on this listener's loop."""

    def __init__(self):
        self.active = self.successes = self.failures = 0
        self.retry_after = 0.0
        self.retired = False
        self.changed = asyncio.Event()

    async def acquire(self, deadline):
        async with asyncio.timeout_at(deadline):
            while not self.retired and time.monotonic() >= self.retry_after:
                if asyncio.get_running_loop().time() >= deadline:
                    return False
                limit = TCP_READY_SLOTS if self.successes and not self.failures else 1
                if self.active < limit:
                    self.active += 1
                    return True
                self.changed.clear()
                await self.changed.wait()
        return False

    def finish(self, started, success):
        self.active -= 1
        self.changed.set()
        if self.retired or success is None:
            return
        if success:
            self.successes += 1
            self.failures = 0
            self.retry_after = 0.0
        elif self.successes == started and time.monotonic() >= self.retry_after:
            # A burst of failures counts once. A more recent success wins.
            self.failures += 1
            delay = min(TCP_BACKOFF_INITIAL * 2 ** min(self.failures - 1, 7),
                        TCP_BACKOFF_MAX)
            self.retry_after = time.monotonic() + delay


_tcp_endpoints: Dict[Tuple[str, int], _TcpEndpoint] = {}


class _SplitterBufferBudget:
    """Bound retained plaintext/ciphertext across all packet coalescers.

    This is a buffer budget, not a limit on total process RSS or traffic.
    Connections that cannot reserve space continue as byte streams instead.
    """

    def __init__(self, limit=128 * 1024 * 1024):
        if type(limit) is not int or limit < 0:
            raise ValueError("Invalid MTProto buffer budget")
        self.limit = limit
        self.used = 0
        self._lock = threading.Lock()

    def reserve(self, size):
        with self._lock:
            if self.used + size > self.limit:
                return False
            self.used += size
            return True

    def release(self, size):
        with self._lock:
            self.used -= size


_splitter_buffer_budget = _SplitterBufferBudget()


def reset_tcp_backoff() -> None:
    for endpoint in _tcp_endpoints.values():
        endpoint.retired = True
        endpoint.changed.set()
    _tcp_endpoints.clear()


def reset_cf_backoff() -> None:
    _cf_backoff.reset()


class CryptoCtx:
    __slots__ = ('clt_dec', 'clt_enc', 'tg_enc', 'tg_dec', 'observation')

    def __init__(self, clt_dec, clt_enc, tg_enc, tg_dec):
        self.clt_dec = clt_dec  # decrypt from client
        self.clt_enc = clt_enc  # encrypt to client
        self.tg_enc = tg_enc    # encrypt to telegram
        self.tg_dec = tg_dec    # decrypt from telegram
        self.observation = None


class MsgSplitter:
    """
    Splits TCP stream data into individual MTProto transport packets
    so each can be sent as a separate WS frame.
    """
    # Packet coalescing is an optimization, not a framing requirement:
    # https://core.telegram.org/mtproto/transports#websocket specifies one
    # duplex byte stream across WebSocket messages. Large MTProto packets
    # therefore stream without accumulating their declared length in RAM.
    # Include a 1 MiB payload, its length field and TDLib's 0..15 padding.
    MAX_COALESCED_PACKET = 1024 * 1024 + 19
    STREAM_CHUNK = 64 * 1024
    __slots__ = ('_proto', '_cipher_buf', '_plain_buf', '_disabled', '_pending_size',
                 '_budget', '_reserved')

    def __init__(self, proto_int: int, *, budget=None):
        self._proto = proto_int
        self._cipher_buf = bytearray()
        self._plain_buf = bytearray()
        self._pending_size = 0
        self._disabled = False
        self._budget = _splitter_buffer_budget if budget is None else budget
        self._reserved = 0

    def split(self, chunk: bytes, plain: bytes) -> List[bytes]:
        if not chunk:
            return []
        if len(chunk) != len(plain):
            self.close()
            raise ValueError("MTProto cipher/plain length mismatch")
        if self._disabled:
            return self._stream_parts(chunk)

        try:
            # Scan a fresh read in place. Only a trailing incomplete packet
            # needs storage from the shared budget.
            if (not self._cipher_buf and len(chunk) <= self.STREAM_CHUNK
                    and type(chunk) is bytes):
                return self._split_packets(chunk, plain)
            # A known packet boundary can be completed in one copy without
            # growing both buffers just to discard them immediately.
            if self._pending_size == len(self._cipher_buf) + len(chunk):
                packet = b''.join((self._cipher_buf, chunk))
                self._clear_buffers()
                return [packet]
            if not self._retain(chunk, plain, 0):
                buffered = bytes(self._cipher_buf)
                self.close()
                return self._stream_parts(buffered) + self._stream_parts(chunk)
            if len(self._cipher_buf) < self._pending_size:
                return []
            return self._split_packets(self._cipher_buf, self._plain_buf)
        except BaseException:
            self.close()
            raise

    def _retain(self, chunk, plain, offset):
        size = len(chunk) - offset
        if size > self.MAX_COALESCED_PACKET or not self._budget.reserve(size * 2):
            return False
        self._reserved += size * 2
        self._cipher_buf.extend(chunk[offset:] if offset else chunk)
        self._plain_buf.extend(plain[offset:] if offset else plain)
        return True

    def _split_packets(self, chunk, plain):
        self._pending_size = 0
        parts = []
        offset = 0
        buf_len = len(chunk)
        while offset < buf_len:
            packet_len = self._next_packet_len(plain, offset, buf_len - offset)
            if packet_len is None or packet_len > buf_len - offset:
                self._pending_size = packet_len or 0
                if chunk is not self._cipher_buf and not self._retain(chunk, plain, offset):
                    self.close()
                    parts.append(chunk[offset:])
                break
            if packet_len <= 0:
                parts.append(bytes(chunk) if offset == 0 else bytes(chunk[offset:]))
                offset = buf_len
                self._disabled = True
                break
            if offset == 0 and packet_len == buf_len:
                if chunk is self._cipher_buf:
                    parts.append(bytes(chunk))
                    self._clear_buffers()
                else:
                    parts.append(chunk)
                return parts
            parts.append(bytes(chunk[offset:offset + packet_len]))
            offset += packet_len

        if offset and chunk is self._cipher_buf:
            # Replace rather than keeping a bytearray's old allocation after
            # consuming its prefix; reservations describe retained bytes.
            self._cipher_buf = self._cipher_buf[offset:]
            self._plain_buf = self._plain_buf[offset:]
            released = offset * 2
            self._reserved -= released
            self._budget.release(released)
        return parts

    @classmethod
    def _stream_parts(cls, chunk):
        if len(chunk) <= cls.STREAM_CHUNK:
            return [chunk] if chunk else []
        return [chunk[offset:offset + cls.STREAM_CHUNK]
                for offset in range(0, len(chunk), cls.STREAM_CHUNK)]

    def _clear_buffers(self):
        self._pending_size = 0
        self._cipher_buf.clear()
        self._plain_buf.clear()
        reserved, self._reserved = self._reserved, 0
        if reserved:
            self._budget.release(reserved)

    def close(self):
        """Release retained data on EOF, cancellation and abandoned sessions."""
        self._disabled = True
        self._clear_buffers()

    def __del__(self):
        try:
            self.close()
        except Exception:
            pass

    def flush(self) -> List[bytes]:
        if not self._cipher_buf:
            return []
        try:
            tail = bytes(self._cipher_buf)
        finally:
            self._clear_buffers()
        return [tail]

    def _next_packet_len(self, plain, offset: int, avail: int) -> Optional[int]:
        """Return the declared length, None for a partial header, or 0 to stream."""
        if avail <= 0:
            return None
        if self._proto == PROTO_ABRIDGED_INT:
            return self._next_abridged_len(plain, offset, avail)
        if self._proto in (PROTO_INTERMEDIATE_INT,
                           PROTO_PADDED_INTERMEDIATE_INT):
            return self._next_intermediate_len(plain, offset, avail)
        return 0

    def _next_abridged_len(self, plain, offset: int, avail: int) -> Optional[int]:
        first = plain[offset]
        if first in (0x7F, 0xFF):
            if avail < 4:
                return None
            payload_len = int.from_bytes(
                plain[offset + 1:offset + 4], 'little') * 4
            header_len = 4
        else:
            payload_len = (first & 0x7F) * 4
            header_len = 1
        if payload_len <= 0:
            return 0
        packet_len = header_len + payload_len
        if packet_len > self.MAX_COALESCED_PACKET:
            return 0
        return packet_len

    def _next_intermediate_len(self, plain, offset: int, avail: int) -> Optional[int]:
        if avail < 4:
            return None
        payload_len = _st_I_le.unpack_from(plain, offset)[0] & 0x7FFFFFFF
        if payload_len <= 0:
            return 0
        packet_len = 4 + payload_len
        if packet_len > self.MAX_COALESCED_PACKET:
            return 0
        return packet_len


async def do_fallback(reader, writer, relay_init, label,
                       dc: int, is_test_dc: bool, is_media: bool, media_tag: str,
                       ctx: CryptoCtx, splitter=None, *, h2_pool=None, proto_tag=None):
    ip_table = DC_TEST_IPS if is_test_dc else DC_DEFAULT_IPS
    if dc not in ip_table:
        log.warning("[%s] Rejected unsupported fallback DC", label)
        return False
    fallback_dst = ip_table.get(dc)
    use_cf = proxy_config.fallback_cfproxy and not is_test_dc
    worker_domains = proxy_config.cfproxy_worker_domains

    methods: List[str] = []

    if worker_domains and fallback_dst:
        methods.append('cf_worker')
    if use_cf:
        methods.append('cf')
    if fallback_dst:
        methods.append('tcp')

    loop = asyncio.get_running_loop()
    # Worker, H2 and CF WebSocket setup share a budget. Keep direct TCP
    # available even when none of the CF endpoints answered.
    cf_deadline = loop.time() + CF_FALLBACK_TIMEOUT
    for method in methods:
        if method == 'cf_worker' and fallback_dst:
            ok = await _cfproxy_worker_fallback(
                reader, writer, relay_init, label, ctx,
                dc=dc, is_test_dc=is_test_dc, is_media=is_media,
                fallback_dst=fallback_dst, splitter=splitter,
                deadline=cf_deadline)
            if ok:
                return True
        elif method == 'cf':
            remaining = cf_deadline - loop.time()
            if remaining <= 0:
                continue
            if is_media and h2_pool is not None and proto_tag is not None:
                try:
                    channel = await asyncio.wait_for(h2_pool.open(dc, label), remaining)
                except asyncio.TimeoutError:
                    channel = None
                if channel is not None:
                    stats.connections_h2 += 1
                    stats.connections_cfproxy += 1
                    await bridge_h2(reader, writer, channel, ctx, proto_tag)
                    return True
            ok = await _cfproxy_fallback(
                reader, writer, relay_init, label, ctx,
                dc=dc, is_media=is_media,
                splitter=splitter, deadline=cf_deadline)
            if ok:
                return True
        elif method == 'tcp' and fallback_dst:
            ok = await _tcp_fallback(
                reader, writer, fallback_dst, 443,
                relay_init, label, ctx)
            if ok:
                return True
    return False


async def _cfproxy_worker_fallback(reader, writer, relay_init, label,
                                   ctx: CryptoCtx,
                                   dc: int, is_test_dc: bool, is_media: bool,
                                   fallback_dst: str,
                                   splitter=None, *, deadline):
    media_tag = ' media' if is_media else ''
    worker_domains = proxy_config.cfproxy_worker_domains
    if not worker_domains:
        return False

    pooled = None if is_test_dc else await cf_worker_pool.get(
        dc, fallback_dst, worker_domains)
    if pooled:
        ws, worker_domain = pooled
        log.info("[%s] DC%d%s -> CF worker pool hit via %s for %s",
                 label, dc, media_tag, worker_domain, fallback_dst)
    else:
        query = urlencode({
            'dst': fallback_dst,
            'dc': str(dc),
        })
        path = f'/apiws?{query}'

        ws = None
        loop = asyncio.get_running_loop()
        secure = not proxy_config.disable_secure
        for worker_domain in cf_worker_pool.available_domains(worker_domains, secure=secure):
            remaining = deadline - loop.time()
            if remaining <= 0:
                break
            log.info("[%s] DC%d%s -> trying CF worker %s for %s",
                     label, dc, media_tag, worker_domain, fallback_dst)

            try:
                ws = await cf_worker_pool.connect_domain(
                    worker_domain, path, timeout=min(remaining, CF_WS_ATTEMPT_TIMEOUT),
                    secure=secure)
            except Exception as exc:
                log.warning("[%s] DC%d%s CF worker %s failed: %s",
                            label, dc, media_tag, worker_domain, repr(exc))
                continue
            if ws is not None:
                break

        if ws is None:
            return False
        if not is_test_dc:
            cf_worker_pool.refill_after_connect(dc, fallback_dst, worker_domains)

    return await _run_cf_relay(reader, writer, ws, relay_init, label, ctx,
                               dc, is_media, deadline=deadline)


async def _cfproxy_fallback(reader, writer, relay_init, label,
                            ctx: CryptoCtx,
                            dc: int, is_media: bool,
                            splitter=None, *, deadline):
    media_tag = ' media' if is_media else ''
    ws = None
    chosen_domain = None

    log.info("[%s] DC%d%s -> trying CF proxy",
            label, dc, media_tag)
    loop = asyncio.get_running_loop()
    connect_started = loop.time()
    secure = not proxy_config.disable_secure

    for base_domain in balancer.get_domains_for_dc(dc):
        remaining = deadline - loop.time()
        if remaining <= 0:
            break
        domain = f'kws{dc}.{base_domain}'
        key = (dc, domain.lower(), secure)
        if not _cf_backoff.ready(key):
            continue
        try:
            ws = await RawWebSocket.connect(domain, domain,
                                            timeout=min(remaining, CF_WS_ATTEMPT_TIMEOUT),
                                            secure=secure)
        except Exception as exc:
            _cf_backoff.failure(key, exc)
            log.warning("[%s] DC%d%s CF proxy failed: %s",
                        label, dc, media_tag, repr(exc))
            continue
        chosen_domain = base_domain
        break

    if ws is None:
        return False

    log.debug('[%s] WS CONNECT DC%d%s route=cf setup_ms=%.0f',
              label, dc, media_tag, (loop.time() - connect_started) * 1000)
    if chosen_domain and balancer.update_domain_for_dc(dc, chosen_domain):
        log.info("[%s] Switched active CF domain", label)

    return await _run_cf_relay(reader, writer, ws, relay_init, label, ctx,
                               dc, is_media, splitter, deadline=deadline)


async def send_relay_init(ws, relay_init: bytes, timeout: float) -> None:
    try:
        async with asyncio.timeout(timeout):
            await ws.send(relay_init)
    except BaseException:
        # The bridge takes ownership only after the first frame is sent.
        # A partially sent init cannot be replayed on another route here.
        try:
            await ws.close()
        except Exception as exc:
            log.debug("Could not close the upstream after relay init: %s", type(exc).__name__)
        raise


async def _run_cf_relay(reader, writer, ws, relay_init, label, ctx,
                        dc, is_media, splitter=None, *, deadline):
    remaining = deadline - asyncio.get_running_loop().time()
    if remaining <= 0:
        await ws.close()
        return False
    await send_relay_init(ws, relay_init, remaining)
    stats.connections_cfproxy += 1
    await bridge_ws_reencrypt(reader, writer, ws, label, ctx,
                               dc=dc, is_media=is_media,
                               splitter=splitter, route="Cloudflare")
    return True


async def _close_tcp_writer(writer):
    writer.close()
    try:
        await asyncio.wait_for(writer.wait_closed(), TCP_CLOSE_TIMEOUT)
    except asyncio.TimeoutError:
        writer.transport.abort()
    except asyncio.CancelledError:
        writer.transport.abort()
        raise
    except OSError:
        pass


async def _tcp_fallback(reader, writer, dst, port, relay_init, label, ctx: CryptoCtx):
    try:
        dst = require_telegram_ip(dst)
        if port != 443:
            raise ValueError("Unsupported Telegram TCP fallback port")
    except ValueError:
        log.warning("[%s] Rejected non-Telegram TCP fallback destination", label)
        return False
    key = (dst, port)
    loop = asyncio.get_running_loop()
    deadline = loop.time() + TCP_SETUP_TIMEOUT
    endpoint = _tcp_endpoints.get(key)
    if endpoint is None:
        endpoint = _tcp_endpoints[key] = _TcpEndpoint()
    try:
        if not await endpoint.acquire(deadline):
            return False
    except asyncio.TimeoutError:
        # A local queue timeout tells us nothing about the remote address.
        return False
    started = endpoint.successes
    success = None
    rw = None
    try:
        remaining = deadline - loop.time()
        setup = asyncio.timeout_at(deadline)
        try:
            if remaining <= 0:
                return False
            log.info("[%s] TCP fallback to %s:%d", label, dst, port)
            async with setup:
                rr, rw = await asyncio.open_connection(dst, port)
                if endpoint.retired:
                    return False
                enable_tcp_keepalive(rw)
                if loop.time() >= deadline:
                    raise asyncio.TimeoutError()
                rw.write(relay_init)
                await rw.drain()
                if endpoint.retired:
                    return False
                if loop.time() >= deadline:
                    raise asyncio.TimeoutError()
            success = True
        except Exception as exc:
            # A queued client may get a slot just before its deadline. Like
            # the native dialer, ignore a timeout dominated by local waiting.
            # A real socket failure, even an early OS timeout, still counts.
            budget_expired = (isinstance(exc, asyncio.TimeoutError)
                              and (setup.expired() or loop.time() >= deadline))
            if not budget_expired or remaining >= TCP_SETUP_TIMEOUT / 2:
                success = False
            log.warning("[%s] TCP fallback to %s:%d failed: %r", label, dst, port, exc)
            return False
        finally:
            endpoint.finish(started, success)

        stats.connections_tcp_fallback += 1
        await _bridge_tcp_reencrypt(reader, writer, rr, rw, label, ctx)
        return True
    finally:
        if rw is not None:
            await _close_tcp_writer(rw)


async def bridge_ws_reencrypt(reader, writer, ws: RawWebSocket, label,
                               ctx: CryptoCtx,
                               dc=None, is_media=False,
                               splitter: Optional[MsgSplitter] = None, route="WebSocket"):
    """
    Bidirectional TCP(client) <-> WS(telegram) with re-encryption.
    client ciphertext → decrypt(clt_key) → encrypt(tg_key) → WS
    WS data → decrypt(tg_key) → encrypt(clt_key) → client TCP
    """
    dc_tag = f"DC{dc}{'m' if is_media else ''}" if dc else "DC?"

    up_bytes = 0
    down_bytes = 0
    up_packets = 0
    down_packets = 0
    start_time = asyncio.get_running_loop().time()
    close_reason = 'normal'
    activity = WsActivity(label, dc_tag) if log.isEnabledFor(logging.DEBUG) else None
    observation = getattr(ctx, "observation", None)
    if observation is not None:
        observation.connected()

    async def tcp_to_ws():
        nonlocal up_bytes, up_packets, close_reason
        try:
            while True:
                chunk = await reader.read(65536)
                if not chunk:
                    if splitter:
                        tail = splitter.flush()
                        if tail:
                            if activity is not None:
                                activity.send_started()
                            await ws.send(tail[0])
                            if activity is not None:
                                activity.sent(len(tail[0]))
                    break
                n = len(chunk)
                if activity is not None:
                    activity.input(n)
                stats.bytes_up += n
                up_bytes += n
                up_packets += 1
                plain = ctx.clt_dec.update(chunk)
                chunk = ctx.tg_enc.update(plain)
                parts = splitter.split(chunk, plain) if splitter else None
                if parts is not None and not parts:
                    continue
                if observation is not None:
                    observation.requested()
                if activity is not None:
                    activity.send_started()
                try:
                    if parts is None:
                        await ws.send(chunk)
                    elif len(parts) > 1:
                        await ws.send_batch(parts)
                    else:
                        await ws.send(parts[0])
                except OSError as exc:
                    # The failed sender can finish first and cancel the receiver
                    # before it observes EOF. Never replay a partial request.
                    if observation is not None:
                        observation.upstream_closed(interrupted=True)
                    close_reason = f"upstream: {type(exc).__name__}"
                    break
                if activity is not None:
                    activity.sent(len(chunk) if parts is None else sum(map(len, parts)))
        except asyncio.CancelledError:
            return
        except (ConnectionError, OSError) as e:
            close_reason = f"client: {type(e).__name__}"
        except Exception as e:
            close_reason = f"client: {type(e).__name__}: {e}"
            log.debug("[%s] tcp->ws ended: %s", label, e)

    async def ws_to_tcp():
        nonlocal down_bytes, down_packets, close_reason
        try:
            while True:
                try:
                    data = await ws.recv()
                except Exception:
                    if observation is not None:
                        observation.upstream_closed(interrupted=True)
                    raise
                if data is None:
                    if observation is not None:
                        observation.upstream_closed(interrupted=getattr(ws, "interrupted", False) is True)
                    if close_reason == 'normal':
                        close_reason = 'upstream: ws_close'
                    break
                if observation is not None:
                    observation.received()
                n = len(data)
                if activity is not None:
                    activity.received(n)
                stats.bytes_down += n
                down_bytes += n
                down_packets += 1
                plain = ctx.tg_dec.update(data)
                data = ctx.clt_enc.update(plain)
                writer.write(data)
                await drain_relay(writer)
                stats.received(n, route)
                if observation is not None:
                    observation.delivered(n)
                if activity is not None:
                    activity.delivered(n)
        except asyncio.CancelledError:
            return
        except (ConnectionError, OSError) as e:
            close_reason = f"upstream: {type(e).__name__}"
        except asyncio.IncompleteReadError:
            close_reason = 'upstream: tcp_reset'
        except Exception as e:
            close_reason = f"upstream: {type(e).__name__}: {e}"
            log.debug("[%s] ws->tcp ended: %s", label, e)

    tasks = [asyncio.create_task(tcp_to_ws()),
             asyncio.create_task(ws_to_tcp())]
    try:
        await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
    finally:
        for t in tasks:
            t.cancel()
        if splitter is not None:
            splitter.close()
        for t in tasks:
            try:
                await t
            except BaseException:
                pass
        elapsed = asyncio.get_running_loop().time() - start_time
        if activity is not None:
            activity.close()
        log.info("[%s] %s WS session closed (%s): "
                 "^%s (%d pkts) v%s (%d pkts) in %.1fs",
                 label, dc_tag, close_reason,
                 human_bytes(up_bytes), up_packets,
                 human_bytes(down_bytes), down_packets,
                 elapsed)
        try:
            await ws.close()
        except BaseException:
            pass
        try:
            await _close_tcp_writer(writer)
        except BaseException:
            pass


async def _bridge_tcp_reencrypt(reader, writer, remote_reader, remote_writer,
                                label, ctx: CryptoCtx):
    """Bidirectional TCP <-> TCP with re-encryption."""
    observation = getattr(ctx, "observation", None)
    if observation is not None:
        observation.connected()

    async def forward(src, dst_w, is_up):
        try:
            while True:
                try:
                    data = await src.read(65536)
                except Exception:
                    if not is_up and observation is not None:
                        observation.upstream_closed(interrupted=True)
                    raise
                if not data:
                    if not is_up and observation is not None:
                        observation.upstream_closed()
                    break
                n = len(data)
                if is_up:
                    if observation is not None:
                        observation.requested()
                    stats.bytes_up += n
                    plain = ctx.clt_dec.update(data)
                    data = ctx.tg_enc.update(plain)
                else:
                    if observation is not None:
                        observation.received()
                    stats.bytes_down += n
                    plain = ctx.tg_dec.update(data)
                    data = ctx.clt_enc.update(plain)
                try:
                    dst_w.write(data)
                    await drain_relay(dst_w)
                except OSError:
                    if is_up and observation is not None:
                        observation.upstream_closed(interrupted=True)
                    raise
                if not is_up:
                    stats.received(n, "TCP")
                    if observation is not None:
                        observation.delivered(n)
        except asyncio.CancelledError:
            pass
        except Exception as e:
            log.debug("[%s] forward ended: %s", label, e)

    tasks = [
        asyncio.create_task(forward(reader, remote_writer, True)),
        asyncio.create_task(forward(remote_reader, writer, False)),
    ]
    try:
        await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
    finally:
        for t in tasks:
            t.cancel()
        for t in tasks:
            try:
                await t
            except BaseException:
                pass
        for w in (writer, remote_writer):
            try:
                await _close_tcp_writer(w)
            except BaseException:
                pass
