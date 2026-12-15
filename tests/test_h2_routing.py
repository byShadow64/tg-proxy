"""H2 belongs to CF fallback, never to the direct route."""
import asyncio
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from proxy import bridge, tg_ws_proxy
from proxy.config import proxy_config
from proxy.utils import PROTO_TAG_INTERMEDIATE


class H2RoutingTest(unittest.IsolatedAsyncioTestCase):
    async def test_direct_pool_hit_never_opens_h2(self):
        reader = Mock()
        writer = Mock()
        writer.get_extra_info.return_value = None
        writer.wait_closed = AsyncMock()
        ws = Mock(send=AsyncMock())
        pool = SimpleNamespace(open=AsyncMock())
        with patch.object(proxy_config, 'dc_redirects', {2: '149.154.167.51'}), \
                patch.object(proxy_config, 'force_test_dc', False), \
                patch.object(tg_ws_proxy, 'cf_h2_pool', pool), \
                patch.object(tg_ws_proxy, 'set_sock_opts'), \
                patch.object(tg_ws_proxy, '_read_client_init', AsyncMock(
                    return_value=(b'', reader, writer, 'test'))), \
                patch.object(tg_ws_proxy, '_try_handshake', return_value=(
                    2, True, PROTO_TAG_INTERMEDIATE, b'')), \
                patch.object(tg_ws_proxy, '_build_crypto_ctx'), \
                patch.object(tg_ws_proxy.ws_pool, 'get', AsyncMock(return_value=ws)), \
                patch.object(tg_ws_proxy, 'bridge_ws_reencrypt', AsyncMock()) as direct, \
                patch.object(tg_ws_proxy, 'do_fallback', AsyncMock()) as fallback:
            await tg_ws_proxy._handle_client(reader, writer, b'')
        direct.assert_awaited_once()
        fallback.assert_not_awaited()
        pool.open.assert_not_awaited()

    async def test_pool_miss_goes_straight_to_fallback_including_test_dcs(self):
        for dc, forced, expected_test in [(2, False, False),
                                          (10002, False, True),
                                          (2, True, True)]:
            with self.subTest(dc=dc, forced=forced):
                reader = Mock()
                writer = Mock(wait_closed=AsyncMock())
                writer.get_extra_info.return_value = None
                with patch.object(proxy_config, 'force_test_dc', forced), \
                        patch.object(tg_ws_proxy, 'set_sock_opts'), \
                        patch.object(tg_ws_proxy, '_read_client_init', AsyncMock(
                            return_value=(b'', reader, writer, 'test'))), \
                        patch.object(tg_ws_proxy, '_try_handshake', return_value=(
                            dc, False, PROTO_TAG_INTERMEDIATE, b'')), \
                        patch.object(tg_ws_proxy, '_build_crypto_ctx'), \
                        patch.object(tg_ws_proxy.ws_pool, 'get', AsyncMock(return_value=None)) as get, \
                        patch('proxy.raw_websocket.RawWebSocket.connect', AsyncMock()) as connect, \
                        patch.object(tg_ws_proxy, 'do_fallback', AsyncMock(return_value=True)) as fallback:
                    await tg_ws_proxy._handle_client(reader, writer, b'')
                get.assert_awaited_once_with(2, False, is_test_dc=expected_test)
                fallback.assert_awaited_once()
                self.assertEqual(fallback.call_args.args[4:7], (2, expected_test, False))
                connect.assert_not_awaited()

    async def test_cf_fallback_order_and_route_guards(self):
        cases = [
            # media, test DC, CF enabled, Worker succeeds, H2 opens, expected
            (True, False, True, False, True, ['h2', 'bridge']),
            (True, False, True, False, False, ['h2', 'ws']),
            (False, False, True, False, True, ['ws']),
            (True, True, True, False, True, ['tcp']),
            (True, False, False, False, True, ['tcp']),
            (True, False, True, True, True, ['worker']),
        ]
        for media, test_dc, cf, worker, opens, expected in cases:
            with self.subTest(expected=expected, media=media, test_dc=test_dc, cf=cf):
                calls = []

                async def open_h2(*args):
                    calls.append('h2')
                    return object() if opens else None

                def route(name):
                    async def run(*args, **kwargs):
                        calls.append(name)
                        return True
                    return run

                pool = SimpleNamespace(open=AsyncMock(side_effect=open_h2))
                with patch.object(proxy_config, 'fallback_cfproxy', cf), \
                        patch.object(proxy_config, 'cfproxy_worker_domains',
                                     ['worker.example'] if worker else []), \
                        patch.object(bridge, 'bridge_h2', side_effect=route('bridge')), \
                        patch.object(bridge, '_cfproxy_fallback', side_effect=route('ws')), \
                        patch.object(bridge, '_cfproxy_worker_fallback', side_effect=route('worker')), \
                        patch.object(bridge, '_tcp_fallback', side_effect=route('tcp')):
                    result = await bridge.do_fallback(
                        Mock(), Mock(), b'', 'test', 2, test_dc, media, '', Mock(),
                        h2_pool=pool, proto_tag=PROTO_TAG_INTERMEDIATE)
                self.assertTrue(result)
                self.assertEqual(calls, expected)

    async def test_cf_route_setups_share_one_deadline_before_trying_direct_tcp(self):
        loop = asyncio.get_running_loop()
        # Keep the fake clock and all whole-second deadlines exactly representable.
        clock = 1000.0
        attempts = []

        async def connect(host, domain, *, timeout, **kwargs):
            nonlocal clock
            attempts.append((host, timeout))
            clock += timeout
            raise asyncio.TimeoutError()

        async def open_h2(*args):
            nonlocal clock
            clock += 2
            return None

        domains = [f'relay{index}.example' for index in range(20)]
        pool = SimpleNamespace(open=AsyncMock(side_effect=open_h2))
        with patch.object(loop, 'time', side_effect=lambda: clock), \
                patch.object(proxy_config, 'fallback_cfproxy', True), \
                patch.object(proxy_config, 'cfproxy_worker_domains', ['worker.example']), \
                patch.object(bridge.cf_worker_pool, 'get', AsyncMock(return_value=None)), \
                patch.object(bridge.balancer, 'get_domains_for_dc', return_value=domains), \
                patch.object(bridge.RawWebSocket, 'connect', side_effect=connect), \
                patch.object(bridge, 'CF_FALLBACK_TIMEOUT', 12.0), \
                patch.object(bridge, 'CF_WS_ATTEMPT_TIMEOUT', 3.0), \
                patch.object(bridge, '_tcp_fallback', AsyncMock(return_value=True)) as tcp:
            self.assertTrue(await bridge.do_fallback(
                Mock(), Mock(), b'', 'test', 2, False, True, '', Mock(),
                h2_pool=pool, proto_tag=PROTO_TAG_INTERMEDIATE))
        self.assertEqual(attempts, [('worker.example', 3.0), ('kws2.relay0.example', 3.0),
                                    ('kws2.relay1.example', 3.0), ('kws2.relay2.example', 1.0)])
        pool.open.assert_awaited_once()
        tcp.assert_awaited_once()

    async def test_cf_socket_is_closed_if_sending_relay_init_fails(self):
        websocket = Mock(send=AsyncMock(side_effect=ConnectionResetError), close=AsyncMock())
        with patch.object(proxy_config, 'fallback_cfproxy', True), \
                patch.object(proxy_config, 'cfproxy_worker_domains', []), \
                patch.object(bridge.balancer, 'get_domains_for_dc', return_value=['relay.example']), \
                patch.object(bridge.balancer, 'update_domain_for_dc'), \
                patch.object(bridge.RawWebSocket, 'connect', return_value=websocket), \
                patch.object(bridge, 'bridge_ws_reencrypt', AsyncMock()) as relay:
            with self.assertRaises(ConnectionResetError):
                await bridge.do_fallback(Mock(), Mock(), b'init', 'test', 2, False, False, '', Mock())
        websocket.send.assert_awaited_once_with(b'init')
        websocket.close.assert_awaited_once()
        relay.assert_not_awaited()
