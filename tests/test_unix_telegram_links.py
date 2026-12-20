import importlib
import subprocess
import sys
from types import SimpleNamespace
from unittest import mock

import pyperclip
import pytest

from utils import tray_common


@pytest.fixture(params=[("linux", "xdg-open"), ("macos", "open")])
def tray(request, monkeypatch):
    module_name, opener = request.param
    with mock.patch.dict(sys.modules, {"pystray": mock.Mock()}):
        module = importlib.import_module(module_name)
    saved = {"host": "127.0.0.1", "port": 1443, "secret": "a" * 32}
    applied = SimpleNamespace(host="127.0.0.2", port=2443, secret="b" * 32, helper_mode="direct")
    monkeypatch.setattr(module, "_config", saved)
    monkeypatch.setattr(tray_common, "_proxy_diagnostics_state", (1, applied))
    running = mock.Mock(return_value=True)
    monkeypatch.setattr(tray_common, "proxy_running", running)
    if module_name == "linux":
        def thread(*, target, args, daemon, name):
            assert daemon and name == "telegram-open"
            return SimpleNamespace(start=lambda: target(*args))

        monkeypatch.setattr(module, "threading", SimpleNamespace(Thread=thread))
        monkeypatch.setattr(module, "get_status", lambda: {"has_update": False})
    return module, opener, running


def test_native_open_and_copy_use_current_listener(tray):
    module, opener, _ = tray
    expected = "tg://proxy?server=127.0.0.2&port=2443&secret=dd" + "b" * 32
    with (
        mock.patch.object(module.subprocess, "run") as launch,
        mock.patch.object(pyperclip, "copy") as copy,
    ):
        module._on_open_in_telegram()
        assert launch.call_args.args == ([opener, expected],)
        assert launch.call_args.kwargs["check"] is True
        assert launch.call_args.kwargs["stderr"] == subprocess.DEVNULL
        copy.assert_not_called()
        module._on_copy_link()
        copy.assert_called_once_with(expected)


def test_menu_actions_still_work_before_starting_the_listener(tray, monkeypatch):
    module, _, running = tray
    menu = mock.Mock()
    monkeypatch.setattr(module, "pystray", menu)
    module._build_menu()
    assert menu.MenuItem.call_args_list[0].args == (module.t("dashboard.open_telegram"), module._on_open_in_telegram)
    assert menu.MenuItem.call_args_list[1].args == (module.t("tray.copy_link"), module._on_copy_link)
    running.return_value = False
    with mock.patch.object(pyperclip, "copy") as copy:
        module._on_copy_link()
        copy.assert_called_once_with("tg://proxy?server=127.0.0.1&port=1443&secret=dd" + "a" * 32)


def test_menu_keeps_connection_actions_first_and_separates_restart_from_quit(tray, monkeypatch):
    module, _, _ = tray
    menu = mock.Mock()
    menu.MenuItem.side_effect = lambda name, callback, **kw: (name, callback, kw)
    monkeypatch.setattr(module, "pystray", menu)
    linux = module.__name__ == "linux"
    if linux:
        monkeypatch.setattr(module, "get_status", lambda: {"has_update": True, "latest": "99.0.0"})
    module._build_menu()
    sep = menu.Menu.SEPARATOR
    commands = [
        (module.t("dashboard.open_telegram"), module._on_open_in_telegram, {"default": True}),
        (module.t("tray.copy_link"), module._on_copy_link, {}),
        sep,
        (module.t("tray.settings"), module._on_edit_config, {}),
        (module.t("tray.log_file"), module._on_open_logs, {}),
        sep,
        (module.t("tray.restart"), module._on_restart, {}),
    ]
    if linux:
        commands.append((module.t("tray.update", current=module.__version__, new="99.0.0"),
                         module._trigger_update_flow, {}))
    menu.Menu.assert_called_once_with(*commands, sep, (module.t("tray.quit_app"), module._on_exit, {}))


@pytest.mark.parametrize("clipboard_available", [True, False])
def test_native_open_failure_falls_back_without_exposing_link(tray, clipboard_available):
    module, opener, _ = tray
    url = "tg://proxy?server=127.0.0.2&port=2443&secret=dd" + "b" * 32
    launch_error = subprocess.CalledProcessError(1, [opener, url])
    copy_error = None if clipboard_available else pyperclip.PyperclipException(url)
    with (
        mock.patch.object(module.subprocess, "run", side_effect=launch_error),
        mock.patch.object(pyperclip, "copy", side_effect=copy_error) as copy,
        mock.patch.object(module, "t", side_effect=lambda key: key),
        mock.patch.object(module, "_show_info") as info,
        mock.patch.object(module, "_show_error") as error,
        mock.patch.object(module, "log") as log,
    ):
        module._on_open_in_telegram()
        copy.assert_called_once_with(url)
        if clipboard_available:
            info.assert_called_once_with("dialog.open_tg_fail_clipboard")
            error.assert_not_called()
        else:
            error.assert_called_once_with("dialog.open_tg_unavailable")
            info.assert_not_called()
        assert url not in str(log.mock_calls)
