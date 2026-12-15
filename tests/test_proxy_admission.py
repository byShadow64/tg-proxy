"""Untrusted loopback clients cannot keep rejected sessions or bypass limits."""
import asyncio
import unittest
from contextlib import ExitStack
from unittest.mock import AsyncMock, Mock, patch

from proxy import tg_ws_proxy
from proxy.config import ProxyConfig


class ClientHandshakeTimeoutTest(unittest.IsolatedAsyncioTestCase):
    async def test_partial_reads_share_one_admission_budget(self):
        async def read(size):
            await asyncio.sleep(.04)
            return bytes(size)

        reader = Mock(readexactly=AsyncMock(side_effect=read))
        with patch.object(tg_ws_proxy, 'CLIENT_INIT_TIMEOUT', .06), \
                patch.object(tg_ws_proxy, 'proxy_config', ProxyConfig()), \
                self.assertRaises(asyncio.TimeoutError):
            await tg_ws_proxy._read_client_init(reader, Mock(), bytes(16), 'local', '')

    async def test_stalled_local_response_releases_admission_slot(self):
        reader = asyncio.StreamReader()
        reader.feed_data(b'G')
        writer = Mock(drain=AsyncMock(side_effect=asyncio.Event().wait),
                      wait_closed=AsyncMock())
        writer.get_extra_info.return_value = ('127.0.0.1', 12345)
        config = ProxyConfig(fake_tls_domain='example.invalid')
        with patch.object(tg_ws_proxy, 'CLIENT_INIT_TIMEOUT', .03), \
                patch.object(tg_ws_proxy, 'proxy_config', config), \
                patch.object(tg_ws_proxy, 'set_sock_opts'), \
                patch.object(tg_ws_proxy, 'stats', Mock(connections_total=0, connections_active=0)) as stats:
            async with asyncio.timeout(.5) as guard:
                await tg_ws_proxy._handle_client(reader, writer, bytes(16))
            self.assertFalse(guard.expired())
            self.assertEqual(stats.connections_active, 0)
        writer.drain.assert_awaited_once()
        writer.close.assert_called_once()
        writer.wait_closed.assert_awaited_once()


class ProxyAdmissionTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.stack = ExitStack()
        config = ProxyConfig(host='127.0.0.1', port=0, pool_size=0,
                             secret='a' * 32, fake_tls_domain='')
        self.stack.enter_context(patch.object(tg_ws_proxy, 'proxy_config', config))
        self.stack.enter_context(patch.object(tg_ws_proxy, 'start_cfproxy_domain_refresh'))
        for pool in (tg_ws_proxy.ws_pool, tg_ws_proxy.cf_worker_pool):
            self.stack.enter_context(patch.object(pool, 'warmup', AsyncMock()))
        self.stack.enter_context(patch.object(tg_ws_proxy, 'MAX_CLIENT_CONNECTIONS', 2))
        self.stack.enter_context(patch.object(tg_ws_proxy, 'MAX_CLIENT_CONNECTIONS_PER_IP', 1))
        self.stack.enter_context(patch.object(tg_ws_proxy, 'LISTENER_CHECK_INTERVAL', .025))
        self.stack.enter_context(patch.object(tg_ws_proxy, 'LISTENER_RESTART_DELAY', .025))
        self.stopping = asyncio.Event()
        self.running = asyncio.create_task(tg_ws_proxy._run(self.stopping))
        for _ in range(100):
            server = tg_ws_proxy._server_instance
            if server is not None:
                break
            await asyncio.sleep(0.01)
        else:
            self.fail('test listener did not start')
        self.port = server.sockets[0].getsockname()[1]
        self.writers = []

    async def asyncTearDown(self):
        for writer in self.writers:
            writer.close()
        self.stopping.set()
        await asyncio.wait_for(self.running, 2)
        await asyncio.gather(*(w.wait_closed() for w in self.writers),
                             return_exceptions=True)
        self.stack.close()

    async def connect(self):
        reader, writer = await asyncio.open_connection('127.0.0.1', self.port)
        self.writers.append(writer)
        return reader, writer

    async def test_listener_recovers_while_existing_client_stays_connected(self):
        first, _ = await self.connect()
        for _ in range(100):
            if tg_ws_proxy._client_tasks:
                break
            await asyncio.sleep(.01)
        self.assertEqual(len(tg_ws_proxy._client_tasks), 1)
        previous = tg_ws_proxy._server_instance
        tg_ws_proxy.proxy_config.port = self.port
        rebound = asyncio.Event()
        real_start = asyncio.start_server
        attempts = 0

        async def restart(*args):
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                raise OSError("transient bind error")
            server = await real_start(*args)
            rebound.set()
            return server

        with patch.object(asyncio, 'start_server', restart):
            previous.close()
            await asyncio.wait_for(rebound.wait(), 2)
        self.assertEqual(attempts, 2)
        self.assertFalse(first.at_eof())
        self.assertEqual(len(tg_ws_proxy._client_tasks), 1)
        # Admission remains shared across the old and new listener.
        second, _ = await self.connect()
        self.assertEqual(await asyncio.wait_for(second.read(1), 1), b'')
        self.stopping.set()
        await asyncio.wait_for(asyncio.shield(self.running), 2)
        self.assertEqual(await asyncio.wait_for(first.read(1), 1), b'')

    async def test_invalid_secret_closes_without_waiting_for_eof(self):
        reader, writer = await self.connect()
        writer.write(b'\0' * 64)
        await writer.drain()
        self.assertEqual(await asyncio.wait_for(reader.read(), 0.5), b'')

    async def test_idle_client_limit_is_released_after_disconnect(self):
        first, first_writer = await self.connect()
        second, _ = await self.connect()
        self.assertEqual(await asyncio.wait_for(second.read(), 0.5), b'')
        self.assertEqual(len(tg_ws_proxy._client_tasks), 1)
        first_writer.close()
        await first_writer.wait_closed()
        for _ in range(100):
            if not tg_ws_proxy._client_tasks:
                break
            await asyncio.sleep(0.001)
        third, third_writer = await self.connect()
        third_writer.write(b'\0' * 64)
        await third_writer.drain()
        self.assertEqual(await asyncio.wait_for(third.read(), 0.5), b'')

    async def test_global_limit_is_enforced_before_starting_handler(self):
        with patch.object(tg_ws_proxy, 'MAX_CLIENT_CONNECTIONS_PER_IP', 10):
            await self.connect()
            await self.connect()
            rejected, _ = await self.connect()
            self.assertEqual(await asyncio.wait_for(rejected.read(), 0.5), b'')
            self.assertEqual(len(tg_ws_proxy._client_tasks), 2)
