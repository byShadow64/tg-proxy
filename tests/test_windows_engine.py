import json
import os
import socket
import sys
import threading
import time
from pathlib import Path
from unittest.mock import Mock, patch

import pytest

from proxy.config import ProxyConfig
from utils.default_config import default_tray_config
from utils.windows_engine import compatible_configuration


_BUFFER_SIZE = 256 * 1024


def test_native_stats_show_only_unambiguous_replies_and_do_not_double_count_workers():
    from proxy.stats import _Stats
    from utils.windows_engine import WindowsEngine, _STAT_FIELDS

    stats = _Stats()
    stats.bytes_down = 31
    stats.connections_ws = 5
    engine = WindowsEngine(None, None, None, stats)
    initial = {key: getattr(stats, key) for key in _STAT_FIELDS}
    sample = dict(accepted=1, active=1, denied=0, invalid_handshakes=0,
                  tcp_connections=0, websocket_connections=1, relay_connections=0,
                  worker_connections=1, helper_connections=0, bytes_up=0, bytes_down=4)
    engine._apply_stats(sample, initial)
    assert stats.last_response is None
    assert stats.connections_ws == 5 and stats.connections_cfproxy == 1
    sample["bytes_down"] = 48
    engine._apply_stats(sample, initial)
    stamp, route = stats.last_response
    assert stamp and route == "Cloudflare" and stats.bytes_down == 79
    engine._apply_stats(sample | dict(active=0), initial)
    assert stats.last_response == (stamp, route)
    engine._apply_stats(sample | dict(bytes_down=128, tcp_connections=1), initial)
    assert stats.last_response[1] == ""
    with pytest.raises(RuntimeError):
        engine._apply_stats(sample | dict(worker_connections=-1), initial)
    assert stats.bytes_down == 159


def direct(**changes):
    settings = {"fallback_cfproxy": False, "pool_size": 0, "dc_redirects": {}, "secret": "4" * 32}
    return ProxyConfig(**(settings | changes))


def test_default_windows_routes_keep_the_full_compatibility_engine():
    assert compatible_configuration(ProxyConfig(), None, _BUFFER_SIZE) is None


@pytest.mark.parametrize("settings", [
    {"fallback_cfproxy": True, "cfproxy_h2_media": True},
    {"pool_size": 4, "dc_redirects": {2: "149.154.167.220"}},
    {"pool_size": 4, "cfproxy_worker_domains": ["worker.example.com"]},
    {"cfproxy_worker_domains": ["worker.example.com"]},
    {"disable_secure": True},
    {"buffer_size": 128 * 1024},
    {"fake_tls_domain": "example.com"},
    {"proxy_protocol": True},
    {"host": "0.0.0.0"},
    {"host": "::1"},
    {"helper_mode": "legacy", "helper_host": "192.0.2.5"},
    {"helper_mode": "tls-pin", "helper_host": "192.0.2.5", "helper_registry": True},
    {"helper_mode": "tls-pin", "helper_host": "192.0.2.5", "helper_fingerprint": "a" * 64,
     "helper_token": "b" * 32},
    {"helper_mode": "tls-pin", "helper_host": "helper.example.com"},
    {"cfproxy_worker_domains": ["https://worker.example.com"]},
])
def test_rust_selection_preserves_incompatible_routes(settings):
    assert compatible_configuration(direct(**settings), None, _BUFFER_SIZE) is None


def test_engine_frame_preserves_test_centers_and_selected_application():
    settings = direct(force_test_dc=True, dc_redirects={2: "149.154.167.220"})
    selected = r"C:\Apps\Telegram\Telegram.exe"
    result = json.loads(compatible_configuration(settings, selected, _BUFFER_SIZE))
    assert result["bind"] == "127.0.0.1:1443"
    assert result["test_data_centers"] is True
    assert result["client_executable"] == selected


@pytest.mark.skipif(sys.platform != "win32" or not os.getenv("TGPROXY_TEST_ENGINE"),
                    reason="requires the isolated Windows Rust engine fixture")
def test_existing_tray_lifecycle_starts_releases_and_restarts_the_rust_listener():
    import psutil

    from proxy.stats import _Stats
    from ui.i18n import t
    from utils import tray_common, windows_engine

    engine = Path(os.environ["TGPROXY_TEST_ENGINE"]).resolve(strict=True)
    with socket.socket() as busy:
        busy.bind(("127.0.0.1", 0))
        busy.listen()
        address = busy.getsockname()
        config = default_tray_config()
        config.update(host=address[0], port=address[1], pool_size=0, dc_ip=[], cfproxy=False,
                      telegram_client_path=psutil.Process().exe())
        native_stats = _Stats()
        with patch.object(windows_engine, "bundled_engine", return_value=engine), \
                patch("proxy.stats.stats", native_stats), \
                patch.object(tray_common, "_proxy_diagnostics_state", (0, None)), \
                patch.object(tray_common, "proxy_config", ProxyConfig()), \
                patch.object(tray_common, "_run", side_effect=AssertionError("Python path selected")):
            reported = threading.Event()
            on_error = Mock(side_effect=lambda _: reported.set())
            try:
                assert tray_common.start_proxy(config, on_error)
                assert reported.wait(5)
                on_error.assert_called_once_with(t("diagnostics.port_busy"))
                assert not tray_common.proxy_listener_ready()
                assert tray_common.stop_proxy()
                busy.close()
                on_error.reset_mock()
                for _ in range(2):
                    assert tray_common.start_proxy(config, on_error)
                    deadline = time.monotonic() + 8
                    while not tray_common.proxy_listener_ready() and time.monotonic() < deadline:
                        time.sleep(0.02)
                    assert tray_common.proxy_listener_ready()
                    with socket.create_connection(address, timeout=1) as client:
                        deadline = time.monotonic() + 2
                        while native_stats.connections_active != 1 and time.monotonic() < deadline:
                            time.sleep(0.02)
                        assert native_stats.connections_active == 1
                        assert tray_common.stop_proxy()
                        assert native_stats.connections_active == 0
                        assert client.recv(1) == b""
                    assert not tray_common.proxy_listener_ready()
                    with pytest.raises(OSError):
                        socket.create_connection(address, timeout=0.25)
                on_error.assert_not_called()
            finally:
                assert tray_common.stop_proxy()
