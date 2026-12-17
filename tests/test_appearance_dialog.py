"""Offscreen desktop preferences, with no network or access to the user's profile."""
import subprocess
import sys
import unittest
from pathlib import Path
from tkinter import TclError
from unittest import mock

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from ui import branding
from ui.appearance_dialog import appearance_values
from ui.ctk_theme import apply_ctk_appearance, ctk_theme_for_platform
from ui.dashboard import build_dashboard
from ui.design import DESIGNS, current_design
from ui.i18n import set_language
from ui.settings import prepare_settings
from utils.default_config import default_tray_config
from utils.live_logs import LiveLogHandler


class AppearanceTest(unittest.TestCase):
    def test_old_and_unrecognized_values_preserve_the_other_choices(self):
        default = {"appearance": "auto", "design": "emerald", "app_icon": "emerald"}
        self.assertEqual(appearance_values({}), default)
        self.assertEqual(appearance_values({"appearance": [], "design": 4, "app_icon": {}}), default)
        self.assertEqual(appearance_values({"appearance": "dark", "app_icon": "pearl"}),
                         {**default, "appearance": "dark", "app_icon": "pearl"})
        for design in DESIGNS:
            for icon in DESIGNS:
                prefs = dict(appearance="dark", design=design, app_icon=icon)
                self.assertEqual(appearance_values(prefs), prefs)
                self.assertFalse(prepare_settings(default, prefs, {}).requires_restart)

    def test_real_dashboard_uses_live_settings_without_restarting(self):
        result = subprocess.run(
            [sys.executable, str(Path(__file__).resolve()), "--native-run"],
            capture_output=True, text=True, timeout=30,
        )
        if "NATIVE_DISPLAY_UNAVAILABLE" in result.stdout:
            self.skipTest("Native Tk display is unavailable")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


def _native():
    import customtkinter as ctk

    try:
        app = ctk.CTk()
    except TclError:
        print("NATIVE_DISPLAY_UNAVAILABLE")
        return
    app.withdraw()
    errors = []
    app.report_callback_exception = lambda *args: errors.append(args)
    set_language("ru")
    apply_ctk_appearance(ctk, "light")
    config = default_tray_config()
    config.update(appearance="light", check_updates=False)
    save, restart, stop, refresh_icons = (mock.Mock() for _ in range(4))

    def pump():
        app.update()
        ready = ctk.BooleanVar(master=app, value=False)
        app.after(160, lambda: ready.set(True))
        app.wait_variable(ready)
        app.update()
        if errors:
            raise errors[0][1].with_traceback(errors[0][2])

    def offscreen(window, width, height, **_):
        window.geometry(f"{width}x{height}+12000+12000")

    with mock.patch("ui.appearance_dialog.place_toplevel", offscreen), \
            mock.patch("ui.dashboard.place_toplevel", offscreen), \
            mock.patch.object(ctk.CTkToplevel, "focus_force"), \
            mock.patch.object(ctk.CTkToplevel, "lift"):
        owner = ctk.CTkToplevel(app)
        owner.withdraw()
        view = build_dashboard(
            ctk, owner, ctk_theme_for_platform(), config, running=lambda: True,
            on_settings=mock.Mock(), on_telegram=mock.Mock(), on_close=mock.Mock(),
            on_restart=restart, on_stop=stop, persist_appearance=save, on_icon_change=refresh_icons,
            config_path="synthetic/config.json", log_source=LiveLogHandler(),
        )
        owner.deiconify()
        pump()
        view.appearance_button.invoke()
        pump()
        dialog = view.appearance_dialog
        view.appearance_button.invoke()
        assert dialog is view.appearance_dialog and dialog.window.winfo_viewable()
        assert len(dialog.buttons["design"]) == len(dialog.buttons["app_icon"]) == 4
        dialog.buttons["appearance"]["dark"].invoke()
        dialog.buttons["design"]["sapphire"].invoke()
        dialog.buttons["app_icon"]["amber"].invoke()
        pump()
        assert dialog.window.winfo_viewable()
        config["port"] = 18661
        with mock.patch("ui.appearance_dialog.messagebox.showerror") as warning:
            save.side_effect = OSError("read only")
            dialog.save_button.invoke()
            warning.assert_called_once()
            assert dialog.window.winfo_exists()
            assert config["appearance"] == "light"
            assert current_design() == branding.current_icon() == "emerald"
            save.side_effect = None
        updates, checks, history = view.updates, view.connection_diagnostics, view.history
        dialog.save_button.invoke()
        pump()
        assert current_design() == view.theme.design == config["design"] == "sapphire"
        assert branding.current_icon() == config["app_icon"] == "amber"
        refresh_icons.assert_called_once()
        assert config["appearance"] == "dark" and ctk.get_appearance_mode() == "Dark"
        assert save.call_args.args[0]["port"] == config["port"] == 18661
        assert owner.cget("fg_color") == view.theme.bg
        assert view.telegram_button.cget("fg_color") == view.theme.accent_fill
        assert view.charts["up"].accent == view.theme.upload_accent
        assert view.appearance_button.winfo_ismapped()
        view.logs_button.invoke()
        view.log_viewer.set_filter(level="WARNING", query="test")
        set_language("en")
        view.refresh()
        pump()
        for key in ("pearl", "amber", "emerald"):
            view.appearance_button.invoke()
            dialog = view.appearance_dialog
            assert dialog.values["app_icon"] == "amber"
            assert dialog.buttons["design"][key].cget("text") == key.capitalize()
            dialog.buttons["design"][key].invoke()
            dialog.save_button.invoke()
            pump()
            assert current_design() == view.theme.design == key
            assert (view.updates, view.connection_diagnostics, view.history) == (updates, checks, history)
            assert view.logs_visible and view.log_viewer.search_var.get() == "test"
            assert view.log_viewer.level_menu.get() == "WARNING"
            assert branding.current_icon() == "amber"
        view.overview_button.invoke()
        view.appearance_button.invoke()
        dialog = view.appearance_dialog
        dialog.reset()
        dialog.cancel()
        pump()
        assert config["appearance"] == "dark" and ctk.get_appearance_mode() == "Dark"
        assert config["app_icon"] == "amber"
        view.appearance_button.invoke()
        dialog = view.appearance_dialog
        dialog.buttons["app_icon"]["pearl"].invoke()
        dialog.save_button.invoke()
        pump()
        assert branding.current_icon() == config["app_icon"] == "pearl"
        assert view.theme.design == config["design"] == "emerald"
        assert refresh_icons.call_count == 2
        restart.assert_not_called()
        stop.assert_not_called()
        view.close()
        pump()
    app.destroy()


if __name__ == "__main__":
    if "--native-run" in sys.argv:
        _native()
    else:
        unittest.main()
