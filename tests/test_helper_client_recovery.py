"""Helper v2 client recovery with in-memory TLS peers and signed test leases."""
import asyncio
import hashlib
import ssl
import struct
import time
import unittest
from unittest.mock import AsyncMock, Mock, call, patch

from cryptography.hazmat.primitives.asymmetric import ec

from proxy import registry_protocol as protocol, tg_ws_proxy
from proxy.config import ProxyConfig
from proxy.helper_conn import (HelperBusy, HelperConnection, HelperLeaseExpired,
                               HelperRouteUnsupported)
from tests.test_telegram_only import SECRET, client_init
from utils import helper_registry as registry
from utils.device_identity import DeviceIdentity


HOST = "192.0.2.10"
DOMAIN = "kws2.web.telegram.org"
CERT = b"synthetic peer certificate"
PIN = hashlib.sha256(CERT).hexdigest()


def lease():
    return registry.HelperLease(HOST, 8444, PIN, "old-test-lease", int(time.time()) + 500)


def peer(data):
    reader = asyncio.StreamReader()
    reader.feed_data(data)
    reader.feed_eof()
    tls = Mock()
    tls.getpeercert.return_value = CERT
    writer = Mock(drain=AsyncMock(), wait_closed=AsyncMock())
    writer.get_extra_info.side_effect = lambda name: tls if name == "ssl_object" else None
    return reader, writer


class HelperRecoveryTest(unittest.IsolatedAsyncioTestCase):
    async def test_pinned_replies_are_classified_without_echoing_server_data(self):
        for reply, error in ((b"BZ", HelperBusy), (b"EX", HelperLeaseExpired),
                             (b"RT", HelperRouteUnsupported), (b"NO", PermissionError),
                             (b"??", PermissionError)):
            reader, writer = peer(struct.pack(">I", len(reply)) + reply)
            with self.subTest(reply=reply), patch("asyncio.open_connection", return_value=(reader, writer)):
                with self.assertRaises(PermissionError) as caught:
                    await HelperConnection.connect_v2(HOST, 8444, PIN, "static-test-token", DOMAIN)
                self.assertIs(type(caught.exception), error)
                self.assertNotIn(reply.decode(), str(caught.exception))
                self.assertEqual(writer.write.call_count, 2)
                writer.close.assert_called_once()

    async def test_invalid_auth_length_is_rejected_without_reading_body(self):
        for size in (0, 1, 3, 16 * 1024 * 1024, 0xffffffff):
            _, writer = peer(b"")
            reader = Mock(readexactly=AsyncMock(return_value=struct.pack(">I", size)))
            with self.subTest(size=size), patch("asyncio.open_connection", return_value=(reader, writer)):
                with self.assertRaises(PermissionError):
                    await HelperConnection.connect_v2(HOST, 8444, PIN, "static-test-token", DOMAIN)
                reader.readexactly.assert_awaited_once_with(4)
                writer.close.assert_called_once()

    async def test_static_token_and_data_frame_sizes_remain_independent_of_auth_limit(self):
        reader, writer = peer(struct.pack(">I2sI4s", 2, b"OK", 4, b"data"))
        with patch("asyncio.open_connection", return_value=(reader, writer)), \
                patch.object(registry, "discover_helper") as discover:
            conn = await HelperConnection.connect_v2(HOST, 8444, PIN, "static-test-token", DOMAIN)
            try:
                self.assertEqual(await conn.recv(), b"data")
            finally:
                await conn.close()
        discover.assert_not_called()

    async def test_pin_mismatch_precedes_credentials_and_recovery(self):
        reader, writer = peer(struct.pack(">I", 2) + b"EX")
        credential = registry.HelperLease(HOST, 8444, "0" * 64, "test-secret")
        with patch("asyncio.open_connection", return_value=(reader, writer)) as dial, \
                patch.object(registry, "discover_helper", return_value=credential) as discover:
            with self.assertRaises(ssl.SSLError):
                await HelperConnection.connect_registered(HOST, DOMAIN)
        dial.assert_awaited_once()
        discover.assert_called_once()
        writer.write.assert_not_called()
        writer.close.assert_called_once()

    async def test_busy_retries_same_credentials_once_before_only_relay_init(self):
        current = lease()
        config = ProxyConfig(helper_mode="tls-pin", helper_registry=True, helper_host=HOST)
        reader = asyncio.StreamReader()
        reader.feed_data(client_init())
        writer = Mock(wait_closed=AsyncMock())
        writer.get_extra_info.return_value = None
        ws = Mock(send=AsyncMock(side_effect=ConnectionResetError), close=AsyncMock())
        with (patch.object(tg_ws_proxy, "proxy_config", config),
              patch.object(tg_ws_proxy, "set_sock_opts"),
              patch.object(tg_ws_proxy.ws_pool, "get", AsyncMock()) as pool,
              patch.object(tg_ws_proxy, "do_fallback", AsyncMock()) as fallback,
              patch.object(registry, "discover_helper", return_value=current) as discover,
              patch.object(HelperConnection, "connect_v2", side_effect=[HelperBusy(), ws]) as dial,
              patch("proxy.helper_conn.random.uniform", return_value=0.2) as jitter,
              patch("proxy.helper_conn.asyncio.sleep", new_callable=AsyncMock) as sleep):
            await tg_ws_proxy._handle_client(reader, writer, SECRET)
        discover.assert_called_once()
        jitter.assert_called_once()
        sleep.assert_awaited_once_with(0.2)
        self.assertEqual(dial.await_args_list, [call(HOST, 8444, PIN, current.token, DOMAIN)] * 2)
        ws.send.assert_awaited_once()
        ws.close.assert_awaited_once()
        pool.assert_not_awaited()
        fallback.assert_not_awaited()

    async def test_no_retry_for_denial_or_unsupported_route(self):
        for error in (PermissionError, HelperRouteUnsupported):
            with self.subTest(error=error), patch.object(registry, "discover_helper", return_value=lease()) as discover, \
                    patch.object(HelperConnection, "connect_v2", side_effect=error) as dial:
                with self.assertRaises(error):
                    await HelperConnection.connect_registered(HOST, DOMAIN)
                dial.assert_awaited_once()
                discover.assert_called_once()

    async def test_busy_then_expired_cannot_start_a_third_attempt(self):
        with patch.object(registry, "discover_helper", return_value=lease()) as discover, \
                patch.object(HelperConnection, "connect_v2", side_effect=[HelperBusy(), HelperLeaseExpired()]) as dial, \
                patch("proxy.helper_conn.asyncio.sleep", new_callable=AsyncMock):
            with self.assertRaises(HelperLeaseExpired):
                await HelperConnection.connect_registered(HOST, DOMAIN)
        self.assertEqual(dial.await_count, 2)
        discover.assert_called_once()

    async def test_stop_during_backoff_prevents_retry(self):
        with patch.object(registry, "discover_helper", return_value=lease()) as discover, \
                patch.object(HelperConnection, "connect_v2", side_effect=HelperBusy) as dial, \
                patch("proxy.helper_conn.asyncio.sleep", side_effect=asyncio.CancelledError):
            with self.assertRaises(asyncio.CancelledError):
                await HelperConnection.connect_registered(HOST, DOMAIN)
        dial.assert_awaited_once()
        self.assertTrue(discover.call_args.kwargs["cancel_event"].is_set())

    async def test_stop_during_renewal_signals_worker_and_prevents_redial(self):
        started, stopped = asyncio.Event(), asyncio.Event()
        loop = asyncio.get_running_loop()

        def discovery(host, *, cancel_event, expired_lease=None):
            if expired_lease is None:
                return lease()
            loop.call_soon_threadsafe(started.set)
            if cancel_event.wait(2):
                loop.call_soon_threadsafe(stopped.set)
            raise registry.RegistryCancelled("cancelled")

        with patch.object(registry, "discover_helper", discovery), \
                patch.object(HelperConnection, "connect_v2", side_effect=HelperLeaseExpired) as dial:
            task = asyncio.create_task(HelperConnection.connect_registered(HOST, DOMAIN))
            await asyncio.wait_for(started.wait(), 1)
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task
            await asyncio.wait_for(stopped.wait(), 1)
        dial.assert_awaited_once()


class LeaseRecoveryTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        key = ec.generate_private_key(ec.SECP256R1())
        identity = DeviceIdentity(ec.generate_private_key(ec.SECP256R1()))
        self.client = registry.RegistryClient(identity, public_key=protocol.encode_public_key(key.public_key()),
                                              ssl_context=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT))
        self.client._registered = True
        self.old = self.client._cache[HOST] = lease()
        now = int(time.time())
        helper_id = protocol.b64encode(b"h" * 16)
        self.pin = "ab" * 32
        descriptor = dict(v=1, helper_id=helper_id, ip=HOST, port=9443, fingerprint=self.pin,
                          iat=now, exp=now + 600, protocol=protocol.PROTOCOL, access=protocol.ACCESS)
        self.fresh = protocol.issue_lease(key, helper_id, identity.device_id, self.pin, now=now)
        self.signed = dict(v=1, descriptor=protocol.sign_envelope(descriptor, key), token=self.fresh)

    async def test_expired_uses_verified_rotated_pin_and_port_on_same_host(self):
        connected = object()
        with patch.object(registry, "_client", self.client), \
                patch.object(self.client, "_authenticate", return_value=self.signed) as auth, \
                patch.object(HelperConnection, "connect_v2", side_effect=[HelperLeaseExpired(), connected]) as dial:
            self.assertIs(await HelperConnection.connect_registered(HOST, DOMAIN), connected)
        auth.assert_awaited_once_with("lease", HOST)
        self.assertEqual(dial.await_args_list, [
            call(HOST, 8444, PIN, self.old.token, DOMAIN), call(HOST, 9443, self.pin, self.fresh, DOMAIN)])

    async def test_simultaneous_expiry_refreshes_once_and_bounds_repeated_expiry(self):
        with patch.object(self.client, "_authenticate", return_value=self.signed) as auth:
            values = await asyncio.gather(*(asyncio.to_thread(self.client.lease, HOST, expired_lease=self.old)
                                            for _ in range(8)))
            self.assertTrue(all(value is values[0] for value in values))
            self.assertEqual(values[0].token, self.fresh)
            for rejected in (values[0], self.old, None):
                with self.assertRaisesRegex(registry.RegistryError, "lease_expired"):
                    await asyncio.to_thread(self.client.lease, HOST, expired_lease=rejected)
            auth.assert_awaited_once_with("lease", HOST)
            self.assertNotIn(HOST, self.client._cache)

    async def test_declined_refresh_cannot_bypass_negative_cache_or_reuse_old_token(self):
        cases = ((429, b'{}', "rate_limited", 60), (403, b'{"error":"denied"}', "device_denied", 60),
                 (503, b'{}', "registry_unavailable", 15))
        for status, body, code, backoff in cases:
            self.client._failures.clear()
            self.client._cache[HOST] = self.old
            response = (f"HTTP/1.1 {status} Error\r\nContent-Type: application/json\r\n"
                        f"Content-Length: {len(body)}\r\n\r\n").encode() + body
            with self.subTest(code=code), patch("asyncio.open_connection", return_value=peer(response)) as dial:
                before = time.monotonic()
                for rejected in (self.old, self.old, None):
                    with self.assertRaisesRegex(registry.RegistryError, code):
                        await asyncio.to_thread(self.client.lease, HOST, expired_lease=rejected)
                self.assertGreaterEqual(self.client._failures[HOST][1], before + backoff)
                self.assertNotIn(HOST, self.client._cache)
                dial.assert_awaited_once()
