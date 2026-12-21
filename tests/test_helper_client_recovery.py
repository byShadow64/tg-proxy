"""Helper v2 client recovery with in-memory TLS peers and signed test leases."""
import asyncio
import hashlib
import ssl
import struct
import threading
import time
import unittest
from unittest.mock import AsyncMock, Mock, call, patch

from cryptography.hazmat.primitives.asymmetric import ec

from proxy import registry_protocol as protocol, tg_ws_proxy
from proxy.config import ProxyConfig
from proxy.helper_conn import (HelperBusy, HelperConnection, HelperLeaseExpired,
                               HelperRouteUnsupported)
from proxy.helper_routes import HelperRoutes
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
    async def test_receiving_last_chunk_and_stop_in_same_turn_preserves_cancellation(self):
        async def read(size):
            loop = asyncio.get_running_loop()
            ready = loop.create_future()
            loop.call_soon(ready.set_result, b"data")
            loop.call_soon(owner.cancel)
            return await ready

        reader = Mock(readexactly=AsyncMock(side_effect=[b"\x00", b"\x00\x00\x04"]), read=read)
        _, writer = peer(b"")
        conn = HelperConnection(reader, writer, DOMAIN, HOST, 8444)
        owner = asyncio.create_task(conn.recv())
        try:
            with self.assertRaises(asyncio.CancelledError):
                await owner
        finally:
            await conn.close()
        writer.close.assert_called_once()

    async def test_helper_setup_does_not_restart_the_budget_after_each_step(self):
        loop = asyncio.get_running_loop()
        clock = loop.time
        for legacy in (False, True):
            elapsed = 0
            reader, writer = peer(struct.pack(">I2s", 2, b"OK"))

            async def dial(*args, **kwargs):
                nonlocal elapsed
                elapsed += 9
                return reader, writer

            async def drain():
                nonlocal elapsed
                elapsed += 7

            writer.drain.side_effect = drain
            with (self.subTest(legacy=legacy), patch.object(loop, "time", lambda: clock() + elapsed),
                  patch("asyncio.open_connection", dial), patch("proxy.helper_conn.HANDSHAKE_TIMEOUT", 15)):
                with self.assertRaises(asyncio.TimeoutError):
                    if legacy:
                        await HelperConnection.connect_legacy(HOST, 8443, DOMAIN)
                    else:
                        await HelperConnection.connect_v2(HOST, 8444, PIN, "test", DOMAIN)
                writer.wait_closed.assert_not_awaited()
                writer.transport.abort.assert_called_once()

    async def test_cancel_during_authorization_does_not_wait_for_tls_shutdown(self):
        _, writer = peer(b"")
        waiting = asyncio.Event()

        async def blocked(size):
            waiting.set()
            await asyncio.Future()

        reader = Mock(readexactly=blocked)
        with patch("asyncio.open_connection", return_value=(reader, writer)):
            task = asyncio.create_task(HelperConnection.connect_v2(HOST, 8444, PIN, "test", DOMAIN))
            await asyncio.wait_for(waiting.wait(), 2)
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task
        writer.wait_closed.assert_not_awaited()
        writer.transport.abort.assert_called_once()

    async def test_stalled_primary_tls_shutdown_cannot_use_up_the_backup_slot(self):
        config = ProxyConfig(helper_mode="tls-pin", helper_auto=True, helper_host=HOST,
                             helper_port=8444, helper_fingerprint=PIN, helper_token="test",
                             helper_backup="192.0.2.11")
        local = asyncio.StreamReader()
        local.feed_data(client_init())
        client = Mock(wait_closed=AsyncMock())
        client.get_extra_info.return_value = None
        _, primary = peer(b"")
        primary.wait_closed.side_effect = asyncio.Event().wait
        backup = Mock(send=AsyncMock(), close=AsyncMock())
        with (patch.object(tg_ws_proxy, "proxy_config", config),
              patch.object(tg_ws_proxy, "set_sock_opts"),
              patch.object(tg_ws_proxy, "AUTO_HELPER_TIMEOUT", .6),
              patch.object(tg_ws_proxy, "bridge_ws_reencrypt") as bridge,
              patch.object(tg_ws_proxy.ws_pool, "get") as pool,
              patch("asyncio.open_connection", return_value=(asyncio.StreamReader(), primary)),
              patch.object(HelperConnection, "connect_registered", return_value=backup) as reserve):
            routes = HelperRoutes(network=lambda dc: 1)
            await asyncio.wait_for(tg_ws_proxy._handle_client(local, client, SECRET, helper_routes=routes), 2)
        primary.wait_closed.assert_not_awaited()
        primary.transport.abort.assert_called_once()
        reserve.assert_awaited_once_with(config.helper_backup, DOMAIN)
        backup.send.assert_awaited_once()
        bridge.assert_awaited_once()
        pool.assert_not_awaited()

    async def test_timing_out_lease_discovery_signals_worker_without_dialing(self):
        async def stalled_worker(*args, **kwargs):
            await asyncio.Future()

        with (patch("proxy.helper_conn.HANDSHAKE_TIMEOUT", .1),
              patch("asyncio.to_thread", side_effect=stalled_worker) as worker,
              patch.object(HelperConnection, "connect_v2") as dial):
            async with asyncio.timeout(2):
                with self.assertRaises(asyncio.TimeoutError):
                    await HelperConnection.connect_registered(HOST, DOMAIN)
        self.assertTrue(worker.call_args.kwargs["cancel_event"].is_set())
        dial.assert_not_awaited()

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

    async def test_rejected_handshake_cannot_hold_retry_until_tls_shutdown(self):
        for reply in (b"BZ", b"EX"):
            refused = peer(struct.pack(">I2s", 2, reply))
            refused[1].wait_closed.side_effect = asyncio.Event().wait
            accepted = peer(struct.pack(">I2s", 2, b"OK"))
            with (self.subTest(reply=reply),
                  patch("asyncio.open_connection", side_effect=[refused, accepted]) as dial,
                  patch.object(registry, "discover_helper", return_value=lease()) as discover,
                  patch("proxy.helper_conn.random.uniform", return_value=0)):
                async with asyncio.timeout(1):
                    conn = await HelperConnection.connect_registered(HOST, DOMAIN)
                await conn.close()
                self.assertEqual(dial.await_count, 2)
                self.assertEqual(discover.call_count, 2 if reply == b"EX" else 1)
                refused[1].close.assert_called_once()
                refused[1].wait_closed.assert_not_awaited()
                refused[1].transport.abort.assert_called_once()
                accepted[1].wait_closed.assert_awaited_once()
                accepted[1].transport.abort.assert_not_called()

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

    async def test_distinct_targets_share_only_registration_and_renew_once_per_address(self):
        self.client._registered = False
        self.client._cache.clear()
        backup = "192.0.2.11"
        both_started = threading.Barrier(2)
        requests = []

        async def authenticate(purpose, target):
            requests.append((purpose, target))
            if purpose == "register":
                await asyncio.sleep(.05)
                return {"v": 1, "device_id": self.client.identity.device_id, "access": protocol.ACCESS}
            # Each worker runs an independent event loop. They must be able
            # to overlap the two network lookups after one registration.
            both_started.wait(timeout=2)
            return registry.HelperLease(target, 8444, PIN, "test-lease", int(time.time()) + 500)

        with patch.object(self.client, "_authenticate", side_effect=authenticate), \
                patch.object(self.client, "_verify_lease", side_effect=lambda result, target: result):
            results = await asyncio.gather(*(asyncio.to_thread(self.client.lease, host)
                                             for host in (HOST, backup, HOST, backup)))
        self.assertIs(results[0], results[2])
        self.assertIs(results[1], results[3])
        self.assertCountEqual(requests, [("register", ""), ("lease", HOST), ("lease", backup)])

    async def test_primary_refresh_never_blocks_backup_or_resurrects_a_revoked_device(self):
        backup = "192.0.2.11"
        previous = self.client._cache[backup] = registry.HelperLease(
            backup, 8444, PIN, "backup", int(time.time()) + 500)
        entered, release = threading.Event(), threading.Event()

        async def authenticate(purpose, target):
            self.assertEqual(purpose, "lease")
            if target == backup:
                raise registry.RegistryError("device_denied")
            entered.set()
            while not release.is_set():
                await asyncio.sleep(.01)
            return self.signed

        with patch.object(self.client, "_authenticate", side_effect=authenticate):
            pending = asyncio.create_task(asyncio.to_thread(self.client.lease, HOST, force=True))
            try:
                self.assertTrue(await asyncio.to_thread(entered.wait, 2))
                # The primary stays held until both the hit and the explicit
                # backup request have returned. No wall-clock race is needed.
                hit = await asyncio.wait_for(asyncio.to_thread(self.client.lease, backup), 1)
                self.assertIs(hit, previous)
                with self.assertRaisesRegex(registry.RegistryError, "device_denied"):
                    await asyncio.wait_for(asyncio.to_thread(self.client.lease, backup, force=True), 1)
                with self.assertRaises(registry.RegistryCancelled):
                    await asyncio.to_thread(self.client.lease, HOST, cancelled=lambda: True)
            finally:
                release.set()
            with self.assertRaisesRegex(registry.RegistryError, "device_denied"):
                await pending
            with self.assertRaisesRegex(registry.RegistryError, "device_denied"):
                await asyncio.to_thread(self.client.lease, HOST, force=True)
            self.assertFalse(self.client._cache)
            self.assertFalse(self.client._inflight)

    async def test_transient_manual_lookup_failure_preserves_only_a_valid_cached_lease(self):
        with patch.object(self.client, "_authenticate", side_effect=registry.RegistryError("registry_unavailable")) as auth:
            with self.assertRaisesRegex(registry.RegistryError, "registry_unavailable"):
                await asyncio.to_thread(self.client.lease, HOST, force=True)
            self.assertIs(await asyncio.to_thread(self.client.lease, HOST), self.old)
            self.client._cache[HOST] = registry.HelperLease(HOST, 8444, PIN, "expired", int(time.time()) - 1)
            with self.assertRaisesRegex(registry.RegistryError, "registry_unavailable"):
                await asyncio.to_thread(self.client.lease, HOST)
            auth.assert_awaited_once()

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
