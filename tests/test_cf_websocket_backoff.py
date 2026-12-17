import asyncio
from collections import deque
from email.utils import formatdate
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch

from proxy import bridge, pool
from proxy.config import proxy_config
from proxy.raw_websocket import WsHandshakeError


class CfWebSocketBackoffTests(unittest.TestCase):
    def setUp(self):
        self.now = 1_000.0
        self.wall_now = 1_800_000_000.0
        clock = SimpleNamespace(monotonic=lambda: self.now, time=lambda: self.wall_now)
        patcher = patch.object(pool, 'time', clock)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.backoff = pool.CfWebSocketBackoff(30.0)
        self.key = ('relay.example', True)

    def test_only_retryable_network_or_http_failures_pause_the_route(self):
        for error in (ConnectionRefusedError(), asyncio.TimeoutError(),
                      *(WsHandshakeError(status, '') for status in (408, 500, 503, 599))):
            with self.subTest(error=error):
                self.backoff.failure(self.key, error)
                self.assertFalse(self.backoff.ready(self.key))
                self.now += 30.0
                self.assertTrue(self.backoff.ready(self.key))

        for error in (ValueError(), *(WsHandshakeError(status, '') for status in
                                     (0, 101, 302, 400, 403, 404))):
            with self.subTest(error=error):
                self.backoff.failure(self.key, error)
                self.assertTrue(self.backoff.ready(self.key))

    def test_retry_after_is_bounded_and_uses_monotonic_expiry(self):
        for header, pause in ((None, 300.0), ('300000', 300.0), ('45', 45.0),
                              ('0', 30.0), ('invalid', 300.0),
                              (formatdate(self.wall_now + 75, usegmt=True), 75.0)):
            with self.subTest(header=header):
                headers = {} if header is None else {'retry-after': header}
                self.backoff.failure(self.key, WsHandshakeError(429, '', headers))
                self.now += pause - 1
                self.wall_now -= 10_000
                self.assertFalse(self.backoff.ready(self.key))
                self.now += 1
                self.wall_now += 10_000
                self.assertTrue(self.backoff.ready(self.key))

    def test_reset_clears_pause_but_later_short_failure_does_not(self):
        self.backoff.failure(self.key, WsHandshakeError(429, ''))
        self.now += 1
        self.backoff.failure(self.key, ConnectionResetError())
        self.now += 30
        self.assertFalse(self.backoff.ready(self.key))
        self.backoff.reset()
        self.assertTrue(self.backoff.ready(self.key))


class CfWebSocketFallbackTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.now = 1_000.0
        patcher = patch.object(pool, 'time', SimpleNamespace(monotonic=lambda: self.now))
        patcher.start()
        self.addCleanup(patcher.stop)
        self.workers = pool._CfWorkerPool()
        patcher = patch.object(bridge, 'cf_worker_pool', self.workers)
        patcher.start()
        self.addCleanup(patcher.stop)
        bridge.reset_cf_backoff()
        self.addCleanup(bridge.reset_cf_backoff)

    async def fallback(self, dc):
        return await bridge.do_fallback(Mock(), Mock(), b'init', 'test', dc,
                                        False, False, '', Mock())

    async def test_ordinary_cf_failure_pauses_only_the_failed_dc_and_tls_mode(self):
        dial = AsyncMock(side_effect=[ConnectionRefusedError(), Mock(), Mock(), Mock()])
        with patch.object(proxy_config, 'fallback_cfproxy', True), \
                patch.object(proxy_config, 'cfproxy_worker_domains', []), \
                patch.object(proxy_config, 'disable_secure', False), \
                patch.object(bridge.balancer, 'get_domains_for_dc', return_value=['relay.example']), \
                patch.object(bridge.balancer, 'update_domain_for_dc'), \
                patch.object(bridge, '_run_cf_relay', AsyncMock(return_value=True)), \
                patch.object(bridge, '_tcp_fallback', AsyncMock(return_value=True)) as tcp, \
                patch.object(bridge.RawWebSocket, 'connect', dial):
            self.assertTrue(await self.fallback(2))
            self.assertTrue(await self.fallback(2))
            self.assertEqual(dial.await_count, 1)
            self.assertEqual(tcp.await_count, 2)
            self.assertTrue(await self.fallback(4))
            with patch.object(proxy_config, 'disable_secure', True):
                self.assertTrue(await self.fallback(2))
            self.now += 30.0
            self.assertTrue(await self.fallback(2))

        self.assertEqual([(call.args[0], call.kwargs['secure']) for call in dial.await_args_list],
                         [('kws2.relay.example', True), ('kws4.relay.example', True),
                          ('kws2.relay.example', False), ('kws2.relay.example', True)])

    async def test_worker_warmup_and_on_demand_share_pause_across_dcs(self):
        domain = 'worker.example'
        dial = AsyncMock(side_effect=[WsHandshakeError(503, ''), Mock()])
        with patch.object(proxy_config, 'fallback_cfproxy', False), \
                patch.object(proxy_config, 'cfproxy_worker_domains', [domain]), \
                patch.object(proxy_config, 'disable_secure', False), \
                patch.object(bridge, '_run_cf_relay', AsyncMock(return_value=True)), \
                patch.object(bridge, '_tcp_fallback', AsyncMock(return_value=True)) as tcp, \
                patch.object(bridge.RawWebSocket, 'connect', dial):
            self.assertIsNone(await self.workers._connect_one([domain], '149.154.167.51', 2))
            self.assertTrue(await self.fallback(4))
            self.assertEqual(dial.await_count, 1)
            tcp.assert_awaited_once()
            self.now += 60.0
            self.assertTrue(await self.fallback(4))
            # The successful dial schedules a background refill. Retire it
            # while the transport mock is still installed, before teardown.
            await self.workers.close()

        self.assertEqual([call.kwargs['secure'] for call in dial.await_args_list], [True, True])
        self.assertTrue(dial.await_args_list[1].kwargs['path'].endswith('&dc=4'))

    async def test_worker_pause_keeps_an_existing_healthy_pooled_socket_available(self):
        domain = 'worker.example'
        socket = Mock(_closed=False)
        socket.writer.transport.is_closing.return_value = False
        socket.reader = asyncio.StreamReader()
        self.workers._idle[2] = deque([(socket, self.now, domain)])
        with patch.object(bridge.RawWebSocket, 'connect',
                          AsyncMock(side_effect=WsHandshakeError(429, ''))):
            self.assertIsNone(await self.workers._connect_one([domain], '149.154.167.51', 4))

        self.assertEqual(self.workers.available_domains([domain], secure=True), [])
        self.assertEqual(self.workers.available_domains([domain], secure=False), [domain])
        with patch.object(self.workers, '_schedule_refill'):
            self.assertEqual(await self.workers.get(2, '149.154.167.51', [domain]),
                             (socket, domain))

    async def test_late_worker_success_does_not_clear_a_new_rate_limit(self):
        domain = 'worker.example'
        earlier_started = asyncio.Event()
        earlier_ready = asyncio.Event()
        connected = Mock()

        async def open_socket(host, name, *, path, **kwargs):
            if path == '/first':
                earlier_started.set()
                await earlier_ready.wait()
                return connected
            raise WsHandshakeError(429, '')

        with patch.object(pool.RawWebSocket, 'connect', side_effect=open_socket):
            first = asyncio.create_task(self.workers.connect_domain(domain, '/first', timeout=1, secure=True))
            await asyncio.wait_for(earlier_started.wait(), 1)
            try:
                with self.assertRaises(WsHandshakeError):
                    await self.workers.connect_domain(domain, '/second', timeout=1, secure=True)
            finally:
                earlier_ready.set()
            self.assertIs(await first, connected)
            self.assertEqual(self.workers.available_domains([domain], secure=True), [])

    async def test_cancellation_reaches_caller_and_does_not_pause_ordinary_cf(self):
        dial = AsyncMock(side_effect=[asyncio.CancelledError(), Mock()])
        with patch.object(proxy_config, 'fallback_cfproxy', True), \
                patch.object(proxy_config, 'cfproxy_worker_domains', []), \
                patch.object(proxy_config, 'disable_secure', False), \
                patch.object(bridge.balancer, 'get_domains_for_dc', return_value=['relay.example']), \
                patch.object(bridge.balancer, 'update_domain_for_dc'), \
                patch.object(bridge, '_run_cf_relay', AsyncMock(return_value=True)), \
                patch.object(bridge, '_tcp_fallback', AsyncMock(return_value=True)) as tcp, \
                patch.object(bridge.RawWebSocket, 'connect', dial):
            with self.assertRaises(asyncio.CancelledError):
                await self.fallback(2)
            self.assertTrue(await self.fallback(2))
            self.assertEqual(dial.await_count, 2)
            tcp.assert_not_awaited()
