import asyncio
import time
import unittest
from unittest.mock import AsyncMock, Mock, patch

from proxy import bridge


class TcpFallbackTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        bridge.reset_tcp_backoff()
        self.addCleanup(bridge.reset_tcp_backoff)
        self.key = ('149.154.167.220', 443)
        self.remote = Mock(drain=AsyncMock(), wait_closed=AsyncMock())
        self.endpoint = bridge._tcp_endpoints[self.key] = bridge._TcpEndpoint()

    async def fallback(self, dst='149.154.167.220', port=443):
        return await bridge._tcp_fallback(
            Mock(), Mock(), dst, port, b'init', 'test', Mock())

    async def test_failure_backoff_doubles_caps_and_skips_new_connections(self):
        with patch.object(bridge.asyncio, 'open_connection',
                          AsyncMock(side_effect=asyncio.TimeoutError())) as connect:
            for delay in (30, 60, 120, 120, 120):
                self.endpoint.retry_after = 0
                start = time.monotonic()
                self.assertFalse(await self.fallback())
                remaining = self.endpoint.retry_after - start
                self.assertGreaterEqual(remaining, delay - .001)
                self.assertLess(remaining, delay + 1)
                count = connect.await_count
                self.assertFalse(await self.fallback())
                self.assertEqual(connect.await_count, count)
        self.assertEqual(self.endpoint.active, 0)

    async def test_other_telegram_ips_are_not_blocked(self):
        self.endpoint.retry_after = time.monotonic() + 60
        with patch.object(bridge.asyncio, 'open_connection', AsyncMock(
                return_value=(Mock(), self.remote))) as connect, \
                patch.object(bridge, '_bridge_tcp_reencrypt', AsyncMock()):
            self.assertTrue(await self.fallback('149.154.167.221'))
            self.assertFalse(await self.fallback(port=80))
        self.assertEqual(connect.await_count, 1)

    async def test_non_telegram_ip_and_nonstandard_port_never_dial(self):
        with patch.object(bridge.asyncio, 'open_connection', AsyncMock()) as connect:
            for dst, port in (('1.2.3.4', 443), ('127.0.0.1', 443),
                              ('149.154.167.220', 6881), ('149.154.167.220', 80)):
                self.assertFalse(await self.fallback(dst, port))
            connect.assert_not_awaited()

    async def test_success_clears_backoff_and_allows_following_sessions(self):
        self.endpoint.failures = 5
        self.endpoint.retry_after = 0
        with patch.object(bridge.asyncio, 'open_connection', AsyncMock(
                return_value=(Mock(), self.remote))) as connect, \
                patch.object(bridge, '_bridge_tcp_reencrypt', AsyncMock()):
            self.assertTrue(await self.fallback())
            self.assertEqual(self.endpoint.failures, 0)
            self.assertEqual(self.endpoint.retry_after, 0)
            self.assertTrue(await self.fallback())
        self.assertEqual(connect.await_count, 2)

    async def test_concurrent_requests_only_start_one_connection_attempt(self):
        started = asyncio.Event()
        release = asyncio.Event()

        async def connect(*args):
            started.set()
            await release.wait()
            raise ConnectionRefusedError()

        with patch.object(bridge.asyncio, 'open_connection', side_effect=connect) as dial:
            first = asyncio.create_task(self.fallback())
            try:
                await asyncio.wait_for(started.wait(), 1)
                pending = asyncio.gather(*(self.fallback() for _ in range(8)))
                await asyncio.sleep(0)
                self.assertFalse(pending.done())
                self.assertEqual(dial.await_count, 1)
                release.set()
                self.assertFalse(await first)
                self.assertEqual(await asyncio.wait_for(pending, 1), [False] * 8)
                self.assertEqual(dial.await_count, 1)
            finally:
                first.cancel()
                await asyncio.gather(first, return_exceptions=True)

    async def test_parallel_clients_get_independent_sockets_after_success(self):
        sockets = [Mock(drain=AsyncMock(), wait_closed=AsyncMock()) for _ in range(8)]
        with patch.object(bridge.asyncio, 'open_connection',
                          side_effect=[(Mock(), sock) for sock in sockets]), \
                patch.object(bridge, '_bridge_tcp_reencrypt', AsyncMock()) as forward:
            results = await asyncio.gather(*(self.fallback() for _ in sockets))
        self.assertEqual(results, [True] * len(sockets))
        self.assertEqual(forward.await_count, len(sockets))
        for sock in sockets:
            sock.write.assert_called_once_with(b'init')
            sock.close.assert_called_once()

    async def test_queue_timeout_neither_dials_nor_penalizes_a_busy_endpoint(self):
        started = asyncio.Event()
        release = asyncio.Event()

        async def connect(*args):
            started.set()
            await release.wait()
            return Mock(), self.remote

        with patch.object(bridge.asyncio, 'open_connection', side_effect=connect) as dial, \
                patch.object(bridge, '_bridge_tcp_reencrypt', AsyncMock()):
            first = asyncio.create_task(self.fallback())
            await asyncio.wait_for(started.wait(), 1)
            with patch.object(bridge, 'TCP_SETUP_TIMEOUT', .025):
                self.assertFalse(await asyncio.wait_for(self.fallback(), 1))
            self.assertEqual(dial.await_count, 1)
            self.assertEqual(self.endpoint.failures, 0)
            release.set()
            self.assertTrue(await first)

    async def test_long_queue_only_exempts_the_shared_deadline_from_backoff(self):
        loop = asyncio.get_running_loop()
        for error in (None, ConnectionRefusedError(), asyncio.TimeoutError()):
            with self.subTest(error=type(error).__name__):
                endpoint = bridge._tcp_endpoints[self.key] = bridge._TcpEndpoint()
                now = loop.time()
                deadline = now + bridge.TCP_SETUP_TIMEOUT
                self.assertTrue(await endpoint.acquire(deadline))

                async def connect(*args):
                    nonlocal now
                    if error is not None:
                        raise error
                    now = deadline
                    await asyncio.sleep(0)
                    return Mock(), self.remote

                with patch.object(loop, 'slow_callback_duration', bridge.TCP_SETUP_TIMEOUT * 2), \
                        patch.object(loop, 'time', lambda: now), \
                        patch.object(bridge.asyncio, 'open_connection', side_effect=connect) as dial:
                    waiting = asyncio.create_task(self.fallback())
                    await asyncio.sleep(0)
                    dial.assert_not_awaited()
                    now = deadline - .05
                    endpoint.finish(0, True)
                    self.assertFalse(await waiting)
                dial.assert_awaited_once()
                self.remote.write.assert_not_called()
                self.assertEqual(endpoint.active, 0)
                self.assertEqual(endpoint.failures, int(error is not None))
                self.assertEqual(endpoint.retry_after > time.monotonic(), error is not None)

    async def test_verified_endpoint_has_four_slots_and_cancel_returns_a_slot(self):
        entries = asyncio.Queue()
        release = asyncio.Event()

        async def connect(*args):
            entries.put_nowait(asyncio.current_task())
            await release.wait()
            return Mock(), Mock(drain=AsyncMock(), wait_closed=AsyncMock())

        with patch.object(bridge, '_bridge_tcp_reencrypt', AsyncMock()):
            with patch.object(bridge.asyncio, 'open_connection', AsyncMock(return_value=(Mock(), self.remote))):
                self.assertTrue(await self.fallback())
            with patch.object(bridge.asyncio, 'open_connection', side_effect=connect) as dial:
                clients = [asyncio.create_task(self.fallback()) for _ in range(9)]
                try:
                    started = [await asyncio.wait_for(entries.get(), 1) for _ in range(4)]
                    self.assertEqual(dial.await_count, 4)
                    started[0].cancel()
                    await asyncio.wait_for(entries.get(), 1)
                    self.assertEqual(dial.await_count, 5)
                finally:
                    release.set()
                    results = await asyncio.gather(*clients, return_exceptions=True)
                self.assertEqual(results.count(True), 8)
                self.assertEqual(self.endpoint.failures, 0)

    async def test_network_reset_retires_queued_dials_and_ignores_late_failure(self):
        started = asyncio.Event()
        failed = asyncio.Event()

        async def connect(*args):
            started.set()
            await failed.wait()
            raise ConnectionResetError()

        with patch.object(bridge.asyncio, 'open_connection', side_effect=connect) as dial:
            first = asyncio.create_task(self.fallback())
            await asyncio.wait_for(started.wait(), 1)
            waiting = asyncio.create_task(self.fallback())
            await asyncio.sleep(0)
            bridge.reset_tcp_backoff()
            try:
                self.assertFalse(await asyncio.wait_for(waiting, 1))
                self.assertEqual(dial.await_count, 1)
            finally:
                failed.set()
                self.assertFalse(await first)
        self.assertEqual(self.endpoint.failures, 0)
        self.assertFalse(bridge._tcp_endpoints)

    async def test_init_failure_closes_socket_and_enters_backoff(self):
        self.remote.drain.side_effect = ConnectionResetError()
        with patch.object(bridge.asyncio, 'open_connection', AsyncMock(
                return_value=(Mock(), self.remote))), \
                patch.object(bridge, '_bridge_tcp_reencrypt', AsyncMock()) as forward:
            self.assertFalse(await self.fallback())
        self.remote.close.assert_called_once()
        forward.assert_not_awaited()
        self.assertGreater(self.endpoint.retry_after, time.monotonic())

    async def test_overlapping_failures_count_once_and_cannot_hide_a_success(self):
        async def late_failure(*args):
            gate = asyncio.get_running_loop().create_future()
            started.put_nowait(gate)
            return await gate

        with patch.object(bridge, '_bridge_tcp_reencrypt', AsyncMock()):
            with patch.object(bridge.asyncio, 'open_connection', AsyncMock(return_value=(Mock(), self.remote))):
                self.assertTrue(await self.fallback())
            started = asyncio.Queue()
            with patch.object(bridge.asyncio, 'open_connection', side_effect=late_failure):
                clients = [asyncio.create_task(self.fallback()) for _ in range(4)]
                try:
                    gates = [await asyncio.wait_for(started.get(), 1) for _ in clients]
                    gates[0].set_exception(ConnectionError())
                    gates[1].set_exception(ConnectionError())
                    await asyncio.sleep(0)
                    self.assertEqual(self.endpoint.failures, 1)
                    self.assertGreater(self.endpoint.retry_after, time.monotonic())
                    gates[2].set_result((Mock(), self.remote))
                    await asyncio.sleep(0)
                    gates[3].set_exception(ConnectionError())
                    self.assertEqual((await asyncio.gather(*clients)).count(True), 1)
                    self.assertEqual(self.endpoint.failures, 0)
                    self.assertEqual(self.endpoint.retry_after, 0)
                finally:
                    for task in clients:
                        task.cancel()
                    await asyncio.gather(*clients, return_exceptions=True)

    async def test_network_reset_during_connect_closes_socket_before_init(self):
        async def connect(*args):
            bridge.reset_tcp_backoff()
            return Mock(), self.remote

        with patch.object(bridge.asyncio, 'open_connection', side_effect=connect):
            self.assertFalse(await self.fallback())
        self.remote.write.assert_not_called()
        self.remote.close.assert_called_once()
        self.assertFalse(bridge._tcp_endpoints)

    async def test_late_drain_cannot_extend_the_dial_budget(self):
        # Keep scheduler delays before the mock dial out of the endpoint's
        # failure accounting. Run the actual asyncio timeout during drain.
        loop = asyncio.get_running_loop()
        clock = loop.time
        origin = clock()
        started = None

        def setup_clock():
            return origin if started is None else origin + (clock() - started)

        async def delayed_drain():
            nonlocal started
            started = clock()
            await asyncio.sleep(1)

        self.remote.drain.side_effect = delayed_drain
        with patch.object(loop, 'time', setup_clock), \
                patch.object(bridge, 'TCP_SETUP_TIMEOUT', .025), \
                patch.object(bridge.asyncio, 'open_connection', AsyncMock(return_value=(Mock(), self.remote))), \
                patch.object(bridge, '_bridge_tcp_reencrypt', AsyncMock()) as forward:
            self.assertFalse(await asyncio.wait_for(self.fallback(), .5))
            forward.assert_not_awaited()
        self.remote.drain.assert_awaited_once()
        self.remote.close.assert_called_once()
        self.assertEqual(self.endpoint.active, 0)
        self.assertEqual(self.endpoint.failures, 1)

    async def test_cancellation_releases_attempt_without_marking_ip_blocked(self):
        started = asyncio.Event()

        async def drain():
            started.set()
            await asyncio.Future()

        self.remote.drain.side_effect = drain
        with patch.object(bridge.asyncio, 'open_connection', AsyncMock(
                return_value=(Mock(), self.remote))):
            task = asyncio.create_task(self.fallback())
            await asyncio.wait_for(started.wait(), 1)
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task
        self.remote.close.assert_called_once()
        self.assertEqual(self.endpoint.active, 0)
        self.assertEqual(self.endpoint.failures, 0)


if __name__ == '__main__':
    unittest.main()
