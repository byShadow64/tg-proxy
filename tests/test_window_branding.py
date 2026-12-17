import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

from tkinter import TclError

from PIL import Image, ImageChops, ImageStat

from ui import branding, ctk_theme, icons
from utils.tray_common import load_icon


ROOT = Path(__file__).resolve().parents[1]
MASTER = ROOT / "ui" / "assets" / "tg_proxy.png"


class ApplicationIconTest(unittest.TestCase):
    def test_icon_changes_independently_of_palette_and_uses_only_packaged_assets(self):
        self.addCleanup(branding.set_app_icon, branding.current_icon())
        original_theme = ctk_theme.ctk_theme_for_platform()
        tray_icons = set()
        for key in ("emerald", "sapphire", "pearl", "amber"):
            preview = branding.icon_preview(key)
            branding.set_app_icon(key)
            self.assertEqual(original_theme, ctk_theme.ctk_theme_for_platform())
            self.assertEqual(preview.tobytes(), load_icon().tobytes())
            tray_icons.add(preview.tobytes())
            with Image.open(ctk_theme.app_icon_path()) as ico:
                self.assertTrue({(16, 16), (32, 32), (256, 256)} <= ico.ico.sizes())
                if key != "emerald":
                    self.assertEqual(preview.tobytes(), ico.ico.getimage((256, 256)).tobytes())
        self.assertEqual(len(tray_icons), 4)
        for key in ("../../unknown", None, [], 7):
            branding.set_app_icon(key)
            self.assertEqual(branding.current_icon(), "emerald")
            self.assertEqual(ctk_theme.app_icon_path(), ROOT / "icon.ico")

    def test_tray_and_both_themes_use_full_color_artwork(self):
        with Image.open(MASTER) as source:
            self.assertEqual(source.size, (1024, 1024))
            self.assertEqual(source.mode, "RGBA")
            self.assertEqual(source.getchannel("A").getextrema(), (0, 255))
            expected = source.resize((256, 256), Image.Resampling.LANCZOS)
        tray = load_icon()
        self.assertEqual(tray.tobytes(), expected.tobytes())
        tray.close()
        for appearance in ("light", "dark"):
            icon = icons.icon_bitmap("logo", ctk_theme.CtkTheme(), 256, appearance=appearance)
            self.assertEqual(icon.tobytes(), expected.tobytes())

    def test_windows_ico_has_shell_sizes_and_matches_the_master(self):
        with Image.open(ROOT / "icon.ico") as ico:
            self.assertEqual(ico.format, "ICO")
            sizes = ico.ico.sizes()
            for side in (16, 20, 24, 32, 40, 48, 64, 128, 256):
                self.assertIn((side, side), sizes)
            for size in sizes:
                tile = ico.ico.getimage(size)
                self.assertEqual(tile.size, size)
                self.assertEqual(tile.mode, "RGBA")
            # ICO encoders use different downsampling filters.
            diff = ImageChops.difference(ico.ico.getimage((256, 256)), load_icon())
            self.assertLess(max(ImageStat.Stat(diff).mean), 10)

    def test_macos_export_uses_the_same_master_from_an_unrelated_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "icon.icns"
            subprocess.run(
                [sys.executable, str(ROOT / "macos.py"), "--render-app-icon", str(output)],
                cwd=directory, check=True, timeout=30,
            )
            with Image.open(output) as icon, Image.open(MASTER) as source:
                self.assertEqual(icon.format, "ICNS")
                self.assertEqual(icon.size, source.size)
                self.assertEqual(icon.convert("RGBA").tobytes(), source.tobytes())


class IconWindow:
    def __init__(self):
        self.icons = []
        self.jobs = {}
        self.bindings = {}

    def winfo_exists(self):
        return True

    def iconbitmap(self, *args, **kwargs):
        self.icons.append((args, kwargs))

    def after(self, delay, callback):
        self.jobs["icon-job"] = callback
        return "icon-job"

    def after_cancel(self, token):
        self.jobs.pop(token, None)

    def bind(self, event, callback, add=None):
        self.bindings[event] = callback


class WindowBrandingTest(unittest.TestCase):
    def setUp(self):
        # IconWindow is a Tk scheduling fixture, not a native HWND. The actual
        # WM_SETICON/WM_GETICON path is covered by test_windows_identity.
        native = mock.patch("utils.windows_identity.install_native_icons")
        self.native_icons = native.start()
        self.addCleanup(native.stop)

    def test_frozen_asset_resolution_uses_bundle_data_directory(self):
        with mock.patch.object(sys, "_MEIPASS", "C:/synthetic-bundle", create=True):
            self.assertEqual(ctk_theme.app_icon_path(), Path("C:/synthetic-bundle/icon.ico"))

    def test_our_icon_is_restored_after_ctk_overwrites_it(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "icon.ico"
            path.touch()
            window = IconWindow()
            with mock.patch.object(ctk_theme.sys, "platform", "win32"), \
                    mock.patch.object(ctk_theme, "app_icon_path", return_value=path):
                ctk_theme.install_window_icon(window)
            self.assertEqual(window.icons[-1], ((str(path),), {}))
            window.iconbitmap("CustomTkinter_icon_Windows.ico")
            window.jobs["icon-job"]()
            self.assertEqual(window.icons[-1], ((str(path),), {}))
            self.assertEqual(self.native_icons.call_count, 2)
            self.native_icons.assert_called_with(window, path)

    def test_hidden_root_can_set_default_icon_and_destroy_cancels_delayed_work(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "icon.ico"
            path.touch()
            window = IconWindow()
            with mock.patch.object(ctk_theme.sys, "platform", "win32"), \
                    mock.patch.object(ctk_theme, "app_icon_path", return_value=path):
                ctk_theme.install_window_icon(window, default=True)
            self.assertEqual(window.icons[-1], ((), {"default": str(path)}))
            window.bindings["<Destroy>"](SimpleNamespace(widget=window))
            self.assertFalse(window.jobs)

    def test_missing_or_invalid_icon_is_reported_without_breaking_window(self):
        window = IconWindow()
        with mock.patch.object(ctk_theme.sys, "platform", "win32"), \
                mock.patch.object(ctk_theme, "app_icon_path", return_value=Path("missing-TG-Proxy.ico")), \
                self.assertLogs(ctk_theme.log, level="WARNING") as captured:
            ctk_theme.install_window_icon(window)
        self.assertIn("Application icon is missing", captured.output[0])
        self.assertFalse(window.icons)
        self.assertFalse(window.jobs)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "icon.ico"
            path.touch()
            with mock.patch.object(ctk_theme.sys, "platform", "win32"), \
                    mock.patch.object(ctk_theme, "app_icon_path", return_value=path), \
                    mock.patch.object(window, "iconbitmap", side_effect=TclError("bad icon")), \
                    self.assertLogs(ctk_theme.log, level="WARNING") as captured:
                ctk_theme.install_window_icon(window)
            self.assertIn("Could not set application icon (TclError)", captured.output[0])


if __name__ == "__main__":
    unittest.main()
