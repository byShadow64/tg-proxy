"""Automatic Helper selection uses actual replies and never replays requests."""
import asyncio
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, call, patch

from proxy import tg_ws_proxy as server
from proxy.bridge import _bridge_tcp_reencrypt, bridge_ws_reencrypt
from proxy.config import ProxyConfig
from proxy.helper_conn import HelperBusy, HelperConnection
from proxy.helper_routes import HelperRoutes
from tests.test_telegram_only import SECRET, client_init
from ui.settings import prepare_settings
from utils import tray_common
from utils.default_config import default_tray_config
from utils.helper_config import backup_helper_ip


class HelperRoutesTest(unittest.TestCase):
    def setUp(self):
        self.now, self.network = 1.0, 0
        self.routes = HelperRoutes(clock=lambda: self.now, network=lambda dc: self.network)

    def choose(self, media=False, dc=2, backup=False):
        helpers, direct = self.routes.select(dc, media, backup)
        if helpers:
            reserve, target = helpers[0]
            return "backup" if reserve else "primary", self.routes.observe(target, media)
        return "direct", self.routes.observe(direct, media)

    def sample(self, path, delay, transfer=None, pause=0):
        name, sample = self.choose(media=transfer is not None)
        self.assertEqual(name, path)
        self.now += .01
        sample.connected()
        self.now += pause
        sample.requested()
        self.now += delay
        sample.delivered(32)
        if transfer is not None:
            self.now += transfer
            sample.delivered(256 * 1024)
        sample.upstream_closed()  # A normal close after a reply is not a failure.

    def test_chat_and_media_have_separate_latency_and_throughput(self):
        self.sample("primary", .1, pause=3)
        self.sample("direct", .2)
        self.sample("primary", .1, transfer=.9)
        self.sample("direct", .2, transfer=.1)
        self.assertEqual(self.choose()[0], "primary")
        self.assertEqual(self.choose(media=True)[0], "direct")

    def test_idle_time_between_media_bursts_does_not_count_as_slow_transfer(self):
        self.sample("primary", .1, transfer=4)
        self.sample("direct", .2, transfer=.1)
        self.assertEqual(self.choose(media=True)[0], "primary")

    def test_network_history_is_bounded_and_expires(self):
        self.sample("primary", .3)
        self.sample("direct", .1)
        self.assertEqual(self.choose()[0], "direct")
        self.assertEqual(self.choose(dc=1)[0], "primary")
        self.network = 1
        self.assertEqual(self.choose()[0], "primary")
        self.network = 0
        self.assertEqual(self.choose()[0], "direct")
        self.now += 601
        self.assertEqual(self.choose()[0], "primary")
        for self.network in range(1, 6):
            self.choose()
        self.network = 0
        self.assertEqual(self.choose()[0], "primary")

    def test_unrequested_data_and_quick_ack_do_not_prove_a_route(self):
        _, sample = self.choose()
        sample.connected()
        sample.delivered(64)
        sample.requested()
        sample.delivered(4)
        sample.upstream_closed()
        self.assertEqual(self.choose(backup=True)[0], "backup")
        self.assertEqual(self.choose(backup=False)[0], "direct")
        self.now += 31
        self.assertEqual(self.choose(backup=True)[0], "primary")

    def test_late_setup_failure_does_not_override_another_connection(self):
        _, stalled = self.choose()
        self.sample("direct", .3)
        self.now += 6
        self.sample("primary", .1)
        stalled.failed()
        self.assertEqual(self.choose(backup=True)[0], "primary")
        self.now += 121
        self.assertEqual(self.choose(backup=True)[0], "direct")

    def test_equal_clock_ticks_do_not_hide_a_new_failure_after_a_reply(self):
        helpers, _ = self.routes.select(2, False, False)
        route = helpers[0][1]
        old = self.routes.observe(route, False)
        current = self.routes.observe(route, False)
        current.connected()
        current.requested()
        current.delivered(32)
        old.failed()
        self.assertEqual(route.retry_after, 0)
        self.routes.observe(route, False).failed()
        self.assertGreater(route.retry_after, self.now)

    def test_recovery_allows_one_primary_before_returning_the_burst(self):
        self.choose(backup=True)[1].failed()
        self.assertEqual(self.choose(backup=True)[0], "backup")
        self.now += 31
        path, trial = self.choose(backup=True)
        self.assertEqual(path, "primary")
        for _ in range(8):
            self.assertNotEqual(self.choose(backup=True)[0], "primary")
        trial.connected()
        trial.requested()
        trial.delivered(32)
        self.assertEqual(self.choose(backup=True)[0], "primary")

    def test_parallel_media_compares_only_one_unproven_path(self):
        self.sample("primary", .05, transfer=.2)
        burst = [self.choose(media=True)[0] for _ in range(16)]
        self.assertEqual(burst, ["direct"] + ["primary"] * 15)

    def test_cold_media_burst_shares_both_paths_in_one_clock_tick(self):
        paths = [self.choose(media=True)[0] for _ in range(16)]
        self.assertEqual(paths, ["primary", "direct"] * 8)

    def test_late_old_reply_cannot_clear_a_newer_failure(self):
        helpers, _ = self.routes.select(2, True, False)
        route = helpers[0][1]
        old = self.routes.observe(route, True)
        old.connected()
        old.requested()
        self.routes.observe(route, True).failed()
        old.delivered(32)
        self.assertGreater(route.retry_after, self.now)
        self.assertIsNone(route.latency)

    def test_confirmed_parallel_download_still_contributes_its_transfer_rate(self):
        helpers, _ = self.routes.select(2, True, False)
        route = helpers[0][1]
        old, newer = (self.routes.observe(route, True) for _ in range(2))
        for flow in (old, newer):
            flow.connected()
            flow.requested()
            flow.delivered(32)
        self.now += .1
        old.delivered(128 * 1024)
        self.assertAlmostEqual(route.transfer, .4)
        old.upstream_closed(interrupted=True)
        self.assertLess(route.last_interruption, 0)

    def test_healthy_direct_beats_unknown_reserve_after_primary_outage(self):
        self.sample("primary", .05)
        self.sample("direct", .2)
        self.choose()[1].failed()
        self.assertEqual(self.choose(backup=True)[0], "direct")

    def test_jitter_does_not_displace_a_confirmed_primary(self):
        self.sample("primary", .10)
        self.sample("direct", .09)
        self.assertEqual(self.choose()[0], "primary")

    def test_waiting_for_local_writes_never_inflates_network_cost(self):
        helpers, _ = self.routes.select(2, True, False)
        route = helpers[0][1]
        active = self.routes.observe(route, True)
        active.connected()
        active.requested()
        for size in (32, 128 * 1024, 128 * 1024):
            self.now += .1
            active.received()
            self.now += 4
            active.delivered(size)
        self.assertAlmostEqual(route.latency, .1)
        self.assertAlmostEqual(route.transfer, .4)
        self.assertEqual(route.degraded_until, 0)

    def test_repeated_stalls_move_only_new_media_connections(self):
        self.sample("primary", .05, transfer=.1)
        self.sample("direct", .5, transfer=.8)
        _, active = self.choose(media=True)
        active.connected()
        active.requested()
        active.delivered(32)
        for expected in ("primary", "direct"):
            self.now += .1
            active.delivered(128 * 1024)
            self.now += 2
            active.delivered(512)
            self.assertEqual(self.choose(media=True)[0], expected)
        self.assertEqual(self.choose()[0], "primary")
        self.now += 31
        self.assertEqual(self.choose(media=True)[0], "primary")
        self.assertEqual(self.choose(media=True)[0], "direct")

    def test_idle_seek_and_ack_cannot_accumulate_stalls(self):
        self.sample("primary", .05, transfer=.1)
        self.sample("direct", .5, transfer=.8)
        _, active = self.choose(media=True)
        active.connected()
        active.requested()
        active.delivered(32)
        for _ in range(3):
            self.now += .1
            active.delivered(128 * 1024)
            self.now += 2
            active.delivered(4)
            active.requested()
            active.delivered(32)
            self.now += 12
            active.delivered(128 * 1024)
        self.assertEqual(self.choose(media=True)[0], "primary")

    def test_repeated_resets_count_once_per_connection_and_expire(self):
        self.sample("primary", .05)
        self.sample("direct", .5)
        for elapsed, expected in ((0, "primary"), (31, "primary"), (1, "direct")):
            self.now += elapsed
            _, flow = self.choose()
            flow.connected()
            flow.requested()
            self.now += .05
            flow.delivered(32)
            flow.upstream_closed(interrupted=True)
            flow.upstream_closed(interrupted=True)
            self.assertEqual(self.choose()[0], expected)

    def test_backup_cannot_point_to_local_or_duplicate_host(self):
        for value in ("::1", "localhost", "127.0.0.1", "10.0.0.1", "224.1.1.1",
                      "fe80::1%12", "::ffff:1.1.1.1", "8.8.8.8", None):
            with self.subTest(value=value), self.assertRaises(ValueError):
                backup_helper_ip(value, "8.8.8.8")
        self.assertEqual(backup_helper_ip(" ", "8.8.8.8"), "")

    def test_runtime_requires_explicit_opt_in_and_resets_on_disable(self):
        cfg = default_tray_config()
        cfg.update(helper_enabled=True, helper_mode="tls-pin", helper_host="8.8.8.8",
                   helper_registry=True, helper_backup="1.1.1.1")
        change = prepare_settings(cfg, {"helper_auto": True}, default_tray_config())
        self.assertTrue(change.requires_restart)
        runtime = ProxyConfig()
        with patch.object(tray_common, "proxy_config", runtime):
            for value in (True, False, "true", 1, None):
                cfg["helper_auto"] = value
                self.assertTrue(tray_common.apply_proxy_config(cfg))
                self.assertEqual(runtime.helper_auto, value is True)
                self.assertEqual(runtime.helper_backup, "1.1.1.1" if value is True else "")
            for mode, enabled in (("legacy", True), ("tls-pin", False)):
                cfg.update(helper_auto=True, helper_mode=mode, helper_enabled=enabled)
                self.assertTrue(tray_common.apply_proxy_config(cfg))
                self.assertFalse(runtime.helper_auto)
                self.assertEqual(runtime.helper_backup, "")


class AutomaticHelperTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.config = ProxyConfig(helper_mode="tls-pin", helper_auto=True, helper_host="8.8.8.8",
                                  helper_port=9443, helper_fingerprint="ab" * 32,
                                  helper_token="private", helper_backup="1.1.1.1")
        self.routes = HelperRoutes(network=lambda dc: 1)
        self.enterContext(patch.object(server, "proxy_config", self.config))
        self.enterContext(patch.object(server, "set_sock_opts"))
        self.pool = self.enterContext(patch.object(server.ws_pool, "get", AsyncMock(return_value=None)))
        self.fallback = self.enterContext(patch.object(server, "do_fallback", AsyncMock(return_value=False)))
        self.primary = self.enterContext(patch.object(HelperConnection, "connect_v2", side_effect=OSError))
        self.ws = Mock(send=AsyncMock(), close=AsyncMock())
        self.reserve = self.enterContext(patch.object(HelperConnection, "connect_registered",
                                                     return_value=self.ws))
        self.legacy = self.enterContext(patch.object(HelperConnection, "connect_legacy"))
        self.bridge = self.enterContext(patch.object(server, "bridge_ws_reencrypt"))

    async def session(self, dc=2):
        reader = asyncio.StreamReader()
        reader.feed_data(client_init(dc=dc))
        writer = Mock(wait_closed=AsyncMock())
        writer.get_extra_info.return_value = None
        await server._handle_client(reader, writer, SECRET, helper_routes=self.routes)
        writer.close.assert_called_once()

    async def test_reserve_discovers_its_own_lease_before_sending(self):
        await self.session()
        domain = "kws2.web.telegram.org"
        self.primary.assert_awaited_once_with("8.8.8.8", 9443, "ab" * 32, "private", domain)
        self.reserve.assert_awaited_once_with("1.1.1.1", domain)
        self.ws.send.assert_awaited_once()
        self.bridge.assert_awaited_once()
        self.pool.assert_not_awaited()
        self.legacy.assert_not_awaited()

    async def test_busy_primary_can_use_reserve_on_media_without_duplicate_init(self):
        self.primary.side_effect = HelperBusy
        await self.session(dc=-2)
        self.primary.assert_awaited_once()
        self.reserve.assert_awaited_once()
        self.pool.assert_not_awaited()
        self.ws.send.assert_awaited_once()
        self.bridge.assert_awaited_once()

    async def test_seek_during_media_setup_skips_unneeded_backup_and_init(self):
        for failure in (False, True):
            with self.subTest(failure=failure):
                reader = asyncio.StreamReader()
                reader.feed_data(client_init(dc=-2))
                writer = Mock(wait_closed=AsyncMock())
                writer.get_extra_info.return_value = None

                async def dial(*args):
                    reader.feed_eof()
                    if failure:
                        raise TimeoutError
                    return self.ws

                self.primary.side_effect = dial
                routes = HelperRoutes(network=lambda dc: 1)
                helpers, _ = routes.select(2, True, True)
                primary = helpers[0][1]
                await server._handle_client(reader, writer, SECRET, helper_routes=routes)
                self.reserve.assert_not_awaited()
                self.pool.assert_not_awaited()
                self.ws.send.assert_not_awaited()
                writer.close.assert_called_once()
                self.assertEqual(primary.retry_after, 0)
        self.ws.close.assert_awaited_once()

    async def test_empty_helper_eof_differs_from_interrupted_frame(self):
        for body, interrupted in ((b"", False), (b"\x00", True), (b"\x00\x00\x00\x01", True)):
            with self.subTest(body=body):
                reader = asyncio.StreamReader()
                reader.feed_data(body)
                reader.feed_eof()
                endpoint = HelperConnection(reader, Mock(), "test", "example.org", 8444)
                self.assertIsNone(await endpoint.recv())
                self.assertIs(endpoint.interrupted, interrupted)

    async def test_after_init_failure_no_replay_and_new_connection_uses_direct(self):
        self.ws.send.side_effect = ConnectionResetError
        await self.session()
        self.pool.assert_not_awaited()
        self.fallback.assert_not_awaited()
        self.ws.close.assert_awaited_once()
        await self.session()
        self.primary.assert_awaited_once()
        self.reserve.assert_awaited_once()
        self.pool.assert_awaited_once()
        self.fallback.assert_awaited_once()

    async def test_failed_reserve_falls_back_without_legacy_or_duplicate_init(self):
        self.reserve.side_effect = PermissionError
        self.pool.return_value = self.ws
        await self.session()
        self.legacy.assert_not_awaited()
        self.ws.send.assert_awaited_once()
        self.assertEqual(self.bridge.await_args.kwargs["route"], "WebSocket")

    async def test_cancel_does_not_trigger_reserve_or_direct(self):
        self.primary.side_effect = asyncio.CancelledError
        await self.session()
        self.reserve.assert_not_awaited()
        self.pool.assert_not_awaited()
        self.legacy.assert_not_awaited()

    async def test_both_helper_dials_share_one_deadline(self):
        closed = []

        async def stalled(host, *args):
            try:
                await asyncio.Future()
            finally:
                closed.append(host)

        self.primary.side_effect = self.reserve.side_effect = stalled
        with patch.object(server, "AUTO_HELPER_TIMEOUT", .2):
            await asyncio.wait_for(self.session(), 1)
        self.assertEqual(closed, ["8.8.8.8", "1.1.1.1"])
        self.pool.assert_awaited_once()
        self.fallback.assert_awaited_once()

    async def test_test_dc_bypasses_helper_and_reserve(self):
        await self.session(dc=10002)
        self.primary.assert_not_awaited()
        self.reserve.assert_not_awaited()
        self.assertEqual(self.pool.await_args, call(2, False, is_test_dc=True))


class ObservationBridgeTest(unittest.IsolatedAsyncioTestCase):
    async def test_failed_first_upstream_write_retires_only_the_failed_route(self):
        for transport in ("ws", "batch", "tcp-write", "tcp-drain"):
            with self.subTest(transport=transport):
                routes = HelperRoutes(network=lambda dc: 1)
                helpers, direct = routes.select(2, False, False)
                target = direct if transport.startswith("tcp") else helpers[0][1]
                identity = SimpleNamespace(update=lambda data: data)
                ctx = SimpleNamespace(observation=routes.observe(target, False),
                                      clt_dec=identity, tg_enc=identity)
                reader = asyncio.StreamReader()
                reader.feed_data(b"request")
                client = Mock(wait_closed=AsyncMock())
                if transport.startswith("tcp"):
                    remote = Mock(wait_closed=AsyncMock(), drain=AsyncMock(), transport=None)
                    if transport == "tcp-write":
                        remote.write.side_effect = ConnectionResetError
                    else:
                        remote.drain.side_effect = asyncio.TimeoutError
                    pump = _bridge_tcp_reencrypt(reader, client, asyncio.StreamReader(), remote, "test", ctx)
                else:
                    remote = Mock(send=AsyncMock(side_effect=ConnectionResetError),
                                  send_batch=AsyncMock(side_effect=asyncio.TimeoutError),
                                  recv=AsyncMock(side_effect=asyncio.Event().wait), close=AsyncMock())
                    splitter = None
                    if transport == "batch":
                        splitter = Mock()
                        splitter.split.return_value = [b"a", b"b"]
                    pump = bridge_ws_reencrypt(reader, client, remote, "test", ctx, splitter=splitter)
                await asyncio.wait_for(pump, 1)
                self.assertGreater(target.retry_after, 0)
                other = helpers[0][1] if target is direct else direct
                self.assertEqual(other.retry_after, 0)
                remote.close.assert_called_once()
                client.close.assert_called_once()

    async def test_local_read_failure_after_request_does_not_penalize_upstream(self):
        for transport in ("ws", "tcp"):
            with self.subTest(transport=transport):
                identity = SimpleNamespace(update=lambda data: data)
                ctx = SimpleNamespace(observation=Mock(), clt_dec=identity, tg_enc=identity)
                reader = Mock(read=AsyncMock(side_effect=[b"request", ConnectionResetError]))
                client = Mock(wait_closed=AsyncMock())
                if transport == "tcp":
                    remote = Mock(wait_closed=AsyncMock(), drain=AsyncMock(), transport=None)
                    pump = _bridge_tcp_reencrypt(reader, client, asyncio.StreamReader(), remote, "test", ctx)
                else:
                    remote = Mock(send=AsyncMock(), close=AsyncMock(),
                                  recv=AsyncMock(side_effect=asyncio.Event().wait))
                    pump = bridge_ws_reencrypt(reader, client, remote, "test", ctx)
                await asyncio.wait_for(pump, 1)
                ctx.observation.requested.assert_called_once()
                ctx.observation.upstream_closed.assert_not_called()

    async def test_credit_after_data_reaches_client_only(self):
        identity = SimpleNamespace(update=lambda data: data)
        for transport in ("ws", "tcp"):
            for fail in (True, False):
                with self.subTest(transport=transport, fail=fail):
                    observed = Mock()
                    ctx = SimpleNamespace(observation=observed, clt_enc=identity, clt_dec=identity,
                                          tg_enc=identity, tg_dec=identity)
                    reader = asyncio.StreamReader()
                    reader.feed_data(b"request")
                    client = Mock(wait_closed=AsyncMock(), drain=AsyncMock(
                        side_effect=ConnectionResetError if fail else None))
                    client.transport = None
                    reply = b"response"
                    if transport == "ws":
                        remote = Mock(send=AsyncMock(), close=AsyncMock(),
                                      recv=AsyncMock(side_effect=[reply, None]))
                        pump = bridge_ws_reencrypt(reader, client, remote, "test", ctx)
                    else:
                        source = asyncio.StreamReader()
                        source.feed_data(reply)
                        source.feed_eof()
                        remote = Mock(wait_closed=AsyncMock(), drain=AsyncMock())
                        remote.transport = None
                        pump = _bridge_tcp_reencrypt(reader, client, source, remote, "test", ctx)
                    await asyncio.wait_for(pump, 1)
                    observed.connected.assert_called_once()
                    observed.requested.assert_called_once()
                    if fail:
                        observed.delivered.assert_not_called()
                    else:
                        observed.delivered.assert_called_once_with(len(reply))
