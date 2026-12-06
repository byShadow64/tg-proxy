import sys
import unittest
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit

from proxy.config import ProxyConfig
from ui import settings_dialog
from utils import tray_common


class SettingsSaveTest(unittest.TestCase):
    def test_unrelated_save_does_not_touch_autorun(self):
        original = dict(tray_common.DEFAULT_CONFIG, language="ru", autostart=False)
        modify_autorun = Mock()
        dialog = settings_dialog.SettingsDialog(
            ctk=Mock(), root=Mock(), widgets=Mock(helper_busy_var=None), config=original,
            defaults=tray_common.DEFAULT_CONFIG, persist=Mock(), refresh_menu=Mock(),
            finish=Mock(), restart=Mock(), include_autostart=True,
            apply_autostart=modify_autorun, read_autostart=lambda: False,
        )
        with patch.object(settings_dialog, "validate_config_form",
                          return_value={"language": "en", "autostart": False}), \
                patch.object(settings_dialog, "set_language"), \
                patch.object(settings_dialog, "apply_logging_verbosity"):
            dialog.save()
        modify_autorun.assert_not_called()
        self.assertEqual(original["language"], "en")


@unittest.skipUnless(sys.platform == "win32", "Windows tray")
class WindowsSettingsSafetyTest(unittest.TestCase):
    def test_disabling_autorun_leaves_another_copy_in_place(self):
        import windows

        with patch.object(windows.winreg, "OpenKey"), \
                patch.object(windows.winreg, "QueryValueEx") as query, \
                patch.object(windows.winreg, "DeleteValue") as delete:
            query.return_value = ('"C:\\Other\\TgWsProxy.exe" --autostart', windows.winreg.REG_SZ)
            windows.set_autostart_enabled(False)
            delete.assert_not_called()
            query.return_value = (windows._autostart_command(), windows.winreg.REG_SZ)
            windows.set_autostart_enabled(False)
            delete.assert_called_once()

    def test_tray_link_uses_running_endpoint_until_settings_are_applied(self):
        import windows

        desired = dict(tray_common.DEFAULT_CONFIG, port=15204, secret="2" * 32)
        active = ProxyConfig(host="127.0.0.2", port=15203, secret="1" * 32)
        clipboard = Mock()
        with patch.object(windows, "_config", desired), patch.object(windows, "pyperclip", clipboard), \
                patch.object(tray_common, "_proxy_diagnostics_state", (3, active)), \
                patch.object(tray_common, "proxy_running", side_effect=[True, False]):
            windows._on_copy_link()
            windows._on_copy_link()
        links = [parse_qs(urlsplit(call.args[0]).query) for call in clipboard.copy.call_args_list]
        self.assertEqual(links[0], {"server": ["127.0.0.2"], "port": ["15203"], "secret": ["dd" + "1" * 32]})
        self.assertEqual(links[1]["port"], ["15204"])

    def test_open_link_uses_the_registered_windows_handler(self):
        import windows

        config = dict(tray_common.DEFAULT_CONFIG, port=15204, secret="2" * 32)
        with patch.object(windows, "connection_config", return_value=config), \
                patch.object(windows.os, "startfile") as open_link, \
                patch.object(windows, "pyperclip") as clipboard:
            windows._on_open_in_telegram()
        open_link.assert_called_once_with(tray_common.tg_proxy_url(config))
        clipboard.copy.assert_not_called()

    def test_open_link_fallback_does_not_display_or_log_the_proxy_key(self):
        import windows

        config = dict(tray_common.DEFAULT_CONFIG, secret="2" * 32)
        link = tray_common.tg_proxy_url(config)
        clipboard = Mock()
        with patch.object(windows, "connection_config", return_value=config), \
                patch.object(windows.os, "startfile", side_effect=OSError(link)), \
                patch.object(windows, "pyperclip", clipboard), \
                patch.object(windows, "_show_info") as info, \
                patch.object(windows, "_show_error") as error, \
                self.assertLogs(windows.log, level="INFO") as messages:
            windows._on_open_in_telegram()
            clipboard.copy.assert_called_once_with(link)
            info.assert_called_once_with(windows.t("dialog.open_tg_fail_clipboard"))
            error.assert_not_called()
            clipboard.copy.side_effect = RuntimeError(link)
            windows._on_open_in_telegram()
            error.assert_called_once_with(windows.t("dialog.open_tg_unavailable"))

        self.assertNotIn(config["secret"], repr(info.call_args))
        self.assertNotIn(config["secret"], repr(error.call_args))
        self.assertNotIn(config["secret"], "\n".join(messages.output))
