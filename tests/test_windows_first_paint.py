"""Windows toplevels must complete their initial layout before becoming visible."""
import subprocess
import sys
import threading
import unittest
from contextlib import ExitStack
from pathlib import Path
from tkinter import TclError, Wm
from types import SimpleNamespace
from unittest import mock


_NATIVE = "--native-run" in sys.argv


@unittest.skipUnless(sys.platform == "win32", "Windows first-paint regression")
class WindowsFirstPaintTest(unittest.TestCase):
    def test_dashboard_and_settings_only_map_after_building(self):
        if not _NATIVE:
            result = subprocess.run(
                [sys.executable, str(Path(__file__).resolve()), "--native-run"],
                capture_output=True, text=True, timeout=30,
            )
            if "NATIVE_DISPLAY_UNAVAILABLE" in result.stdout:
                self.skipTest("Native Tk display unavailable")
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            return

        import customtkinter as ctk
        import windows as app
        from ui import ctk_theme, dashboard
        from utils.default_config import default_tray_config

        try:
            parent = ctk.CTk()
        except TclError as exc:
            print("NATIVE_DISPLAY_UNAVAILABLE")
            self.skipTest(f"Native Tk display unavailable: {exc}")
        self.addCleanup(parent.destroy)
        parent.withdraw()
        errors, snapshots = [], {}
        parent.report_callback_exception = lambda *args: errors.append(args)
        ctk_theme.apply_ctk_appearance(ctk, "dark")
        real_dashboard = app.build_dashboard
        real_form = app.install_tray_config_form
        real_buttons = app.install_tray_config_buttons
        real_attributes = Wm.attributes

        def place_offscreen(window, width, height, **_):
            window.geometry(f"{width}x{height}+12000+12000")

        def pump():
            done = ctk.BooleanVar(master=parent, value=False)
            parent.after(60, lambda: done.set(True))
            parent.wait_variable(done)
            parent.update()

        def note_map(event):
            snapshot = snapshots.get(event.widget)
            if snapshot is not None:
                snapshot["maps"].append(snapshot["ready"])

        def begin_build(window):
            snapshots[window] = {"ready": False, "maps": [], "reveals": []}
            window.geometry("+12000+12000")
            # CTk widgets may enter a nested event loop during construction.
            # Run the pending title-bar callbacks before laying out any body.
            pump()
            snapshots[window]["mapped_early"] = bool(window.winfo_ismapped())

        def build_dashboard(ctk_api, window, *args, **kwargs):
            begin_build(window)
            view = real_dashboard(ctk_api, window, *args, **kwargs)
            snapshots[window]["ready"] = True
            snapshots[window]["controls"] = view.overview_button, view.telegram_button
            return view

        def build_form(ctk_api, frame, *args, **kwargs):
            begin_build(frame.winfo_toplevel())
            return real_form(ctk_api, frame, *args, **kwargs)

        def build_buttons(ctk_api, frame, *args, **kwargs):
            result = real_buttons(ctk_api, frame, *args, **kwargs)
            snapshot = snapshots[frame.winfo_toplevel()]
            snapshot["ready"] = True
            snapshot["controls"] = result
            return result

        def watch_attributes(window, *args, **kwargs):
            if window in snapshots and len(args) == 2 and args[0] == "-alpha" and float(args[1]) > 0:
                snapshot = snapshots[window]
                controls = snapshot.get("controls", ())
                snapshot["reveals"].append(bool(controls) and all(control.winfo_viewable() for control in controls))
            return real_attributes(window, *args, **kwargs)

        def assert_initial_paint(window):
            self.assertIsNotNone(window)
            pump()
            snapshot = snapshots[window]
            self.assertFalse(snapshot["mapped_early"], snapshot)
            self.assertTrue(snapshot["maps"], snapshot)
            self.assertTrue(all(snapshot["maps"]), snapshot)
            self.assertEqual(snapshot["reveals"], [True], snapshot)
            self.assertTrue(window.winfo_viewable())
            self.assertFalse(errors)

        config = default_tray_config()
        config.update(check_updates=False, autostart=False)
        parent.bind_all("<Map>", note_map, add="+")
        with ExitStack() as stack:
            for name in ("_dashboard_window", "_dashboard_view", "_settings_window",
                         "_settings_widgets", "_settings_requested_page", "_tray_icon"):
                stack.enter_context(mock.patch.object(app, name, None))
            for name in ("_dashboard_opening", "_dashboard_logs_requested", "_settings_opening"):
                stack.enter_context(mock.patch.object(app, name, False))
            replacements = {
                "_config": config,
                "ensure_ctk_thread": lambda *_: True,
                "ctk_run_dialog": lambda build: build(threading.Event()),
                "build_dashboard": build_dashboard,
                "install_tray_config_form": build_form,
                "install_tray_config_buttons": build_buttons,
                "is_autostart_enabled": lambda: False,
                "_supports_autostart": lambda: False,
                "place_toplevel": place_offscreen,
            }
            for name, substitute in replacements.items():
                stack.enter_context(mock.patch.object(app, name, substitute))
            stack.enter_context(mock.patch.object(dashboard, "place_toplevel", place_offscreen))
            stack.enter_context(mock.patch.object(ctk_theme, "center_ctk_geometry", place_offscreen))
            stack.enter_context(mock.patch.object(Wm, "attributes", watch_attributes))
            stack.enter_context(mock.patch.object(ctk.CTkToplevel, "focus_force"))
            stack.enter_context(mock.patch.object(
                app.threading, "Thread", side_effect=lambda *, target, **_: SimpleNamespace(start=target),
            ))
            popup = stack.enter_context(mock.patch.object(app, "_show_error"))
            app._on_show_dashboard()
            popup.assert_not_called()
            assert_initial_paint(app._dashboard_window)
            app._edit_config_dialog()
            popup.assert_not_called()
            assert_initial_paint(app._settings_window)


if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    if _NATIVE:
        sys.argv.remove("--native-run")
    unittest.main()
