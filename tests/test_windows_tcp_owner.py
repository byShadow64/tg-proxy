"""Verify application admission with real TCP ownership data on Windows."""

import asyncio
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, Mock, patch

import psutil

from proxy import tg_ws_proxy
from proxy.config import ProxyConfig
from tests.test_telegram_only import SECRET, client_init
from utils import tray_common
from utils.windows_tcp_owner import WindowsTcpOwner, validate_loopback_host


class LoopbackOnlyTest(unittest.TestCase):
    def test_application_restriction_cannot_use_a_public_listener(self):
        validate_loopback_host("127.0.0.1")
        for host in ("0.0.0.0", "192.168.1.2", "::1", "localhost", "127.1", None):
            with self.subTest(host=host), self.assertRaises(ValueError):
                validate_loopback_host(host)

    def test_owner_requires_exact_canonical_name_and_consistent_tuple(self):
        peer, listener = ("127.0.0.1", 54120), ("127.0.0.1", 54321)
        path = r"C:\Example\Telegram.exe"
        process = Mock()
        process.is_running.return_value = True
        with patch("utils.windows_tcp_owner.validate_client_path", return_value=path):
            owner = WindowsTcpOwner(path)
        with patch("utils.windows_tcp_owner.psutil.Process", return_value=process), \
                patch("utils.windows_tcp_owner.validate_client_path", return_value=path.lower()), \
                patch.object(owner, "_owner", return_value=123):
            self.assertFalse(owner.allows(peer, listener))
        with patch("utils.windows_tcp_owner.psutil.Process", return_value=process), \
                patch("utils.windows_tcp_owner.validate_client_path", return_value=path), \
                patch.object(owner, "_owner", side_effect=[123, 456]):
            self.assertFalse(owner.allows(peer, listener))


@unittest.skipUnless(sys.platform == "win32", "Windows TCP owner table")
class WindowsTcpOwnerTest(unittest.IsolatedAsyncioTestCase):
    async def proxy_connection(self, selected):
        config = ProxyConfig(host="127.0.0.1", port=0, pool_size=0, secret=SECRET.hex(),
                             fallback_cfproxy=False, cfproxy_h2_media=False)
        stop = asyncio.Event()
        with (patch.object(tg_ws_proxy, "proxy_config", config),
              patch.object(tg_ws_proxy.ws_pool, "get", AsyncMock(return_value=None)) as route,
              patch.object(tg_ws_proxy, "do_fallback", AsyncMock(return_value=False)) as fallback):
            owner = WindowsTcpOwner(selected)
            running = asyncio.create_task(tg_ws_proxy._run(stop, client_owner=owner.allows))
            writer = None
            try:
                for _ in range(200):
                    server = tg_ws_proxy._server_instance
                    if server is not None:
                        break
                    await asyncio.sleep(0.01)
                else:
                    self.fail("Test listener did not start")
                reader, writer = await asyncio.open_connection("127.0.0.1", server.sockets[0].getsockname()[1])
                writer.write(client_init())
                await writer.drain()
                # Windows can either EOF or reset when unread data is denied.
                try:
                    self.assertEqual(await asyncio.wait_for(reader.read(), 3), b"")
                except ConnectionResetError:
                    pass
            finally:
                if writer is not None:
                    writer.close()
                    try:
                        await asyncio.wait_for(writer.wait_closed(), 3)
                    except ConnectionResetError:
                        pass
                stop.set()
                await asyncio.wait_for(running, 3)
        return route.await_count, fallback.await_count

    async def test_selected_executable_can_use_valid_mtproto(self):
        self.assertEqual(await self.proxy_connection(psutil.Process().exe()), (1, 1))

    async def test_different_path_is_denied_even_with_same_filename_and_valid_mtproto(self):
        actual = Path(psutil.Process().exe())
        with tempfile.TemporaryDirectory() as temporary:
            selected = Path(temporary) / actual.name
            shutil.copyfile(actual, selected)
            self.assertEqual(await self.proxy_connection(str(selected)), (0, 0))

    async def test_tray_rejects_nonloopback_profile_before_starting(self):
        error = Mock()
        self.assertFalse(tray_common.start_proxy({
            "host": "0.0.0.0", "telegram_client_path": psutil.Process().exe(),
        }, error))
        error.assert_called_once()
