import asyncio
import unittest
from unittest.mock import AsyncMock, Mock, patch

from proxy import tg_ws_proxy
from proxy.config import ProxyConfig
from tests.test_telegram_only import SECRET, client_init


class RelayInitializationTest(unittest.IsolatedAsyncioTestCase):
    async def run_failed_init(self, ws, *, helper, send_started=None):
        reader = asyncio.StreamReader()
        reader.feed_data(client_init())
        reader.feed_eof()
        writer = Mock(wait_closed=AsyncMock())
        writer.get_extra_info.return_value = None
        config = ProxyConfig(
            helper_mode='tls-pin' if helper else 'off',
            helper_host='helper.example' if helper else '',
        )
        with (
            patch.object(tg_ws_proxy, 'proxy_config', config),
            patch.object(tg_ws_proxy, 'set_sock_opts'),
            patch.object(tg_ws_proxy.ws_pool, 'get', AsyncMock(return_value=ws)) as pooled,
            patch.object(tg_ws_proxy.HelperConnection, 'connect_v2',
                         AsyncMock(return_value=ws)) as connect_helper,
            patch.object(tg_ws_proxy, 'bridge_ws_reencrypt', AsyncMock()) as relay,
            patch.object(tg_ws_proxy, 'do_fallback', AsyncMock()) as fallback,
        ):
            task = asyncio.create_task(tg_ws_proxy._handle_client(reader, writer, SECRET))
            try:
                if send_started is not None:
                    await asyncio.wait_for(send_started.wait(), 1)
                    task.cancel()
                done, _ = await asyncio.wait({task}, timeout=1)
                self.assertIn(task, done)
                await task
            finally:
                if not task.done():
                    task.cancel()
                    await task

        used_route, unused_route = (connect_helper, pooled) if helper else (pooled, connect_helper)
        used_route.assert_awaited_once()
        unused_route.assert_not_awaited()
        ws.send.assert_awaited_once()
        ws.close.assert_awaited_once()
        relay.assert_not_awaited()
        fallback.assert_not_awaited()
        writer.close.assert_called_once()

    async def test_first_send_failure_closes_pool_and_helper_transports(self):
        for helper in (False, True):
            with self.subTest(helper=helper):
                ws = Mock(send=AsyncMock(side_effect=ConnectionResetError), close=AsyncMock())
                await self.run_failed_init(ws, helper=helper)

    async def test_cancellation_during_first_send_closes_pool_and_helper_transports(self):
        for helper in (False, True):
            with self.subTest(helper=helper):
                send_started = asyncio.Event()

                async def blocked_send(_):
                    send_started.set()
                    await asyncio.Future()

                ws = Mock(send=AsyncMock(side_effect=blocked_send), close=AsyncMock())
                await self.run_failed_init(ws, helper=helper, send_started=send_started)

    async def test_first_send_timeout_closes_transport(self):
        async def blocked_send(_):
            await asyncio.Future()

        ws = Mock(send=AsyncMock(side_effect=blocked_send), close=AsyncMock())
        with patch.object(tg_ws_proxy, 'RELAY_INIT_TIMEOUT', 0.02):
            await self.run_failed_init(ws, helper=False)
