"""Length-framed WebSocket adapter for a remote TG WS Helper."""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import random
import ssl
import struct
import threading
import time
from contextlib import asynccontextmanager
from typing import Optional

from .raw_websocket import drain_relay, enable_tcp_keepalive

MAX_FRAME_SIZE = 16 * 1024 * 1024
WRITE_CHUNK = 64 * 1024
HANDSHAKE_TIMEOUT = 15.0
FRAME_TIMEOUT = 120.0
CLOSE_TIMEOUT = 5.0
_HEADER = struct.Struct(">I")


class HelperBusy(PermissionError):
    """The registered connection quota is currently full."""


class HelperLeaseExpired(PermissionError):
    """The pinned Helper no longer accepts this signed lease."""


class HelperRouteUnsupported(PermissionError):
    """The Helper does not serve the requested Telegram route."""


def normalize_fingerprint(value: str) -> str:
    normalized = value.lower().replace(":", "").replace(" ", "")
    if any(ch not in "0123456789abcdef" for ch in normalized):
        return ""
    return normalized


class HelperConnection:
    """Drop-in send/recv/close transport for ``bridge_ws_reencrypt``.

    The v2 client completes TLS and checks the certificate pin before it sends
    either the bearer token or the requested Telegram route.
    """

    def __init__(self, reader, writer, domain: str, host: str, port: int):
        self.reader = reader
        self.writer = writer
        self.domain = domain
        self.host = host
        self.port = port
        self._closed = False
        self.interrupted = False
        self._send_lock = asyncio.Lock()
        self.last_pong = time.monotonic()
        enable_tcp_keepalive(writer)

    @classmethod
    async def connect_registered(cls, host: str, domain: str) -> "HelperConnection":
        from utils.helper_registry import discover_helper

        cancelled = threading.Event()

        async def connect(lease):
            return await cls.connect_v2(host, lease.port, lease.fingerprint, lease.token, domain)

        try:
            # Discovery, connection and at most one retry share one deadline.
            async with asyncio.timeout(HANDSHAKE_TIMEOUT):
                lease = await asyncio.to_thread(discover_helper, host, cancel_event=cancelled)
                try:
                    return await connect(lease)
                except HelperBusy:
                    await asyncio.sleep(random.uniform(0.15, 0.35))
                except HelperLeaseExpired:
                    lease = await asyncio.to_thread(discover_helper, host,
                                                    cancel_event=cancelled, expired_lease=lease)
                return await connect(lease)
        finally:
            cancelled.set()

    @classmethod
    @asynccontextmanager
    async def _handshake(cls, host, port, domain, **options):
        loop = asyncio.get_running_loop()
        deadline = loop.time() + HANDSHAKE_TIMEOUT
        async with asyncio.timeout_at(deadline):
            reader, writer = await asyncio.open_connection(host, port, **options)
            conn = cls(reader, writer, domain, host, port)
            try:
                yield conn
                # Buffered writes and reads can finish without yielding to the timer.
                if loop.time() >= deadline:
                    raise asyncio.TimeoutError
            except (asyncio.CancelledError, asyncio.TimeoutError):
                # Waiting for TLS shutdown here would consume the reserve's time.
                conn._abort()
                raise
            except PermissionError:
                # The peer has rejected authorization. No application frames
                # are pending. Keep the retry budget even if TLS never closes.
                try:
                    writer.close()
                except Exception:
                    pass
                conn._abort()
                raise
            except BaseException:
                await conn.close()
                raise

    @classmethod
    async def connect_v2(cls, host: str, port: int, fingerprint: str,
                         token: str, domain: str) -> "HelperConnection":
        expected = normalize_fingerprint(fingerprint)
        if len(expected) != 64:
            raise ValueError("Helper TLS fingerprint must be a SHA-256 hex digest")
        if not token:
            raise ValueError("Helper token is not configured")
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE
        async with cls._handshake(host, port, domain, ssl=context, server_hostname=None) as conn:
            ssl_obj = conn.writer.get_extra_info("ssl_object")
            certificate = ssl_obj.getpeercert(binary_form=True) if ssl_obj else None
            actual = hashlib.sha256(certificate or b"").hexdigest()
            if not certificate or not hmac.compare_digest(actual, expected):
                raise ssl.SSLError("Helper certificate fingerprint mismatch")
            await conn._write_handshake_frame(token.encode("utf-8"))
            await conn._write_handshake_frame(domain.encode("ascii"))
            # All authorization replies are exactly two bytes. Reject other
            # lengths before buffering an untrusted body.
            if _HEADER.unpack(await conn.reader.readexactly(4))[0] != 2:
                raise PermissionError("Invalid Helper authorization reply")
            response = await conn.reader.readexactly(2)
            if response == b"BZ":
                raise HelperBusy("Helper connection quota exhausted")
            if response == b"EX":
                raise HelperLeaseExpired("Helper lease expired")
            if response == b"RT":
                raise HelperRouteUnsupported("Helper route unsupported")
            if response != b"OK":
                raise PermissionError("Helper rejected authorization or route")
            return conn

    @classmethod
    async def connect_legacy(cls, host: str, port: int,
                             domain: str) -> "HelperConnection":
        async with cls._handshake(host, port, domain) as conn:
            await conn._write_handshake_frame(domain.encode("ascii"))
            return conn

    async def _write_handshake_frame(self, data: bytes) -> None:
        if len(data) > MAX_FRAME_SIZE:
            raise ValueError("Helper frame exceeds 16 MiB")
        self.writer.write(_HEADER.pack(len(data)) + data)
        await self.writer.drain()

    async def _read_frame(self, timeout: float = FRAME_TIMEOUT, *,
                          allow_idle: bool = False) -> Optional[bytes]:
        # Keep I/O in the owner's task. On Python 3.11 wait_for can lose
        # cancellation when its inner read completes in the same loop turn.
        first = await self.reader.readexactly(1) if allow_idle else b""
        try:
            async with asyncio.timeout(timeout):
                header = first + await self.reader.readexactly(4 - len(first))
        except asyncio.IncompleteReadError:
            self.interrupted = True
            raise
        size = _HEADER.unpack(header)[0]
        if size > MAX_FRAME_SIZE:
            raise ValueError("Helper frame exceeds 16 MiB")
        if allow_idle:
            body = bytearray()
            while len(body) < size:
                async with asyncio.timeout(timeout):
                    chunk = await self.reader.read(min(size - len(body), 64 * 1024))
                if not chunk:
                    self.interrupted = True
                    raise asyncio.IncompleteReadError(bytes(body), size)
                if len(chunk) == size:
                    return chunk
                body.extend(chunk)
            return bytes(body)
        async with asyncio.timeout(timeout):
            return await self.reader.readexactly(size)

    async def send(self, data: bytes) -> None:
        if len(data) > MAX_FRAME_SIZE:
            raise ValueError("Helper frame exceeds 16 MiB")
        # A large payload is still one frame. Do not queue it all in TLS or
        # let another sender insert a header between its writes.
        async with self._send_lock:
            if self._closed:
                raise ConnectionError("Helper connection closed")
            try:
                self.writer.write(_HEADER.pack(len(data)) + data[:WRITE_CHUNK])
                await drain_relay(self.writer, FRAME_TIMEOUT)
                for offset in range(WRITE_CHUNK, len(data), WRITE_CHUNK):
                    self.writer.write(data[offset:offset + WRITE_CHUNK])
                    await drain_relay(self.writer, FRAME_TIMEOUT)
            except BaseException:
                # The peer may be waiting for the remainder of this frame.
                self._closed = True
                self._abort()
                raise

    async def send_batch(self, parts: list) -> None:
        for part in parts:
            await self.send(part)

    async def send_ping(self) -> None:
        return

    async def recv(self) -> Optional[bytes]:
        if self._closed:
            return None
        try:
            data = await self._read_frame(FRAME_TIMEOUT, allow_idle=True)
            self.last_pong = time.monotonic()
            return data
        except asyncio.IncompleteReadError:
            self._closed = True
            return None
        except (ConnectionError, OSError, asyncio.TimeoutError):
            self.interrupted = True
            self._closed = True
            return None

    async def close(self) -> None:
        self._closed = True
        try:
            self.writer.close()
            async with asyncio.timeout(CLOSE_TIMEOUT):
                await self.writer.wait_closed()
        except asyncio.CancelledError:
            self._abort()
            raise
        except Exception:
            self._abort()

    def _abort(self) -> None:
        try:
            self.writer.transport.abort()
        except Exception:
            pass
