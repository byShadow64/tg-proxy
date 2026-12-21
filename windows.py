from __future__ import annotations

import sys

# Updater copies must dispatch before UI, portable migration, logging and mutexes.
from utils.update_installer import acknowledge_update, bootstrap_dispatch, update_ack_pending

_update_bootstrap_result = bootstrap_dispatch()
if _update_bootstrap_result is not None:
    raise SystemExit(_update_bootstrap_result)

import ctypes
from utils.windows_identity import set_application_identity

set_application_identity()

import os
import threading
import time
import winreg

from pathlib import Path
from typing import Optional
from tkinter import TclError

try:
    import pyperclip
except ImportError:
    pyperclip = None

try:
    import pystray
except ImportError:
    pystray = None

try:
    import customtkinter as ctk
except ImportError:
    ctk = None

try:
    from PIL import Image
except ImportError:
    Image = None

from proxy import __version__, get_link_host

from utils.win32_theme import (
    is_windows_dark_theme, 
    apply_windows_dark_theme,
)
from utils.tray_common import (
    APP_NAME, CONFIG_FILE, DEFAULT_CONFIG, FIRST_RUN_MARKER, IS_FROZEN,
    acquire_lock, bootstrap, check_ipv6_warning, check_update_async, connection_config, ctk_run_dialog,
    diagnostics_snapshot,
    ensure_ctk_thread, ensure_dirs, load_config, load_icon, log,
    proxy_running, proxy_listener_ready, quit_ctk, recover_proxy_after_update_stop, restart_pending,
    release_lock, restart_proxy, save_config, start_proxy, stop_proxy,
    stop_proxy_for_update, tg_proxy_url,
)
from utils.update_check import find_asset, get_status
from utils.windows_update import apply_update, asset_name
from utils.windows_activation import InstanceActivation, request_activation
from ui.ctk_tray_ui import (
    install_tray_config_buttons, install_tray_config_form,
    populate_first_run_window, tray_settings_scroll_and_footer,
)
from ui.ctk_theme import (
    CONFIG_DIALOG_FRAME_PAD, CONFIG_DIALOG_SIZE, FIRST_RUN_SIZE,
    create_ctk_toplevel, create_hidden_ctk_toplevel, ctk_theme_for_platform, fit_ctk_label,
    glass_panel, main_content_frame,
    install_window_icon, map_ctk_toplevel, present_ctk_dialog,
)
from ui.window_placement import place_toplevel
from ui.ctk_controls import create_action_button
from ui.i18n import t
from ui.update_button import installer_message
from ui.settings_dialog import SettingsDialog
from ui.dashboard import build_dashboard
from ui.design import set_design

_tray_icon: Optional[object] = None
_config: dict = {}
_exiting = False
_win_mutex_handle = None
_update_flow_lock = threading.Lock()
_update_install_lock = threading.Lock()
_settings_condition = threading.Condition()
_installing_update = False
_dashboard_window = None
_dashboard_view = None
_dashboard_opening = False
_dashboard_logs_requested = False
_settings_window = None
_settings_widgets = None
_settings_opening = False
_settings_requested_page = None
_instance_activation = None
_ACTIVATION_EVENT = f"Local\\{APP_NAME}_ShowDashboard"

_ERROR_ALREADY_EXISTS = 183


def _window_exists(window) -> bool:
    """A recovered Tk interpreter cannot query windows owned by the old one."""
    try:
        return window is not None and bool(window.winfo_exists())
    except (TclError, RuntimeError):
        return False


def _dashboard_closed(done: threading.Event) -> None:
    global _dashboard_window, _dashboard_view
    _dashboard_window = None
    _dashboard_view = None
    log.info("Dashboard closed")
    done.set()


def _acquire_win_mutex() -> bool | None:
    global _win_mutex_handle
    try:
        kernel32 = ctypes.windll.kernel32
        kernel32.CreateMutexW.restype = ctypes.c_void_p
        kernel32.CreateMutexW.argtypes = [ctypes.c_void_p, ctypes.c_bool, ctypes.c_wchar_p]
        handle = kernel32.CreateMutexW(None, True, f"Local\\{APP_NAME}_SingleInstance")
        if kernel32.GetLastError() == _ERROR_ALREADY_EXISTS:
            kernel32.CloseHandle(ctypes.c_void_p(handle))
            return False
        if not handle:
            return None
        _win_mutex_handle = handle
        return True
    except Exception:
        return None


def _release_win_mutex() -> None:
    global _win_mutex_handle
    if _win_mutex_handle:
        try:
            kernel32 = ctypes.windll.kernel32
            kernel32.ReleaseMutex(ctypes.c_void_p(_win_mutex_handle))
            kernel32.CloseHandle(ctypes.c_void_p(_win_mutex_handle))
        except Exception:
            pass
        _win_mutex_handle = None

# win32 dialogs

_u32 = ctypes.windll.user32
_u32.MessageBoxW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_wchar_p, ctypes.c_uint]
_u32.MessageBoxW.restype = ctypes.c_int

_MB_OK_ERR = 0x10
_MB_OK_INFO = 0x40
_MB_YESNO_Q = 0x24
_IDYES = 6


def _show_error(text: str, title: Optional[str] = None) -> None:
    _u32.MessageBoxW(None, text, title or t("app.error_title"), _MB_OK_ERR)


def _show_info(text: str, title: Optional[str] = None) -> None:
    _u32.MessageBoxW(None, text, title or t("app.name"), _MB_OK_INFO)


def _ask_yes_no(text: str, title: Optional[str] = None) -> bool:
    return _u32.MessageBoxW(None, text, title or t("app.name"), _MB_YESNO_Q) == _IDYES


def _format_update_notes(notes: str) -> str:
    if not isinstance(notes, str):
        return ""
    text = notes[:32768].replace("\r\n", "\n").replace("\r", "\n")
    lines = []
    for line in text.split("\n"):
        line = "".join(char for char in line if char == "\t" or char.isprintable()).rstrip()
        prefix, separator, label = line.partition(" ")
        if separator and prefix and not prefix.strip("#"):
            line = label
        elif line.startswith(("- ", "* ", "+ ")):
            line = "• " + line[2:]
        lines.append(line)
    return "\n".join(lines).strip()


def update_ctk_form(
    text: str, title: Optional[str] = None, asset: Optional[dict] = None,
    *, notes: str = "",
) -> None:
    title = title or t("app.name")
    notes = _format_update_notes(notes)
    if ctk is None or not ensure_ctk_thread(ctk, _config.get("appearance", "auto")):
        preview = "\n".join(notes[:760].split("\n")[:9]).rstrip()
        if len(preview) < len(notes):
            preview += "…"
        message = f'{text}\n\n{t("update.notes_title")}\n{preview or t("update.notes_empty")}'
        if asset:
            if _ask_yes_no(message + "\n\n" + t("update.confirm_install"), title):
                _perform_update(asset)
        else:
            _show_info(message + "\n\n" + t("update.install_unavailable"), title)
        return

    def _build(done: threading.Event) -> None:
        theme = ctk_theme_for_platform()
        width, height = (520, 365) if notes else (410, 218)
        root = create_ctk_toplevel(
            ctk,
            title=title,
            width=width,
            height=height,
            theme=theme,
            topmost=True,
            resizable=bool(notes),
            defer_show=True,
        )
        surface = glass_panel(ctk, root, theme, tint=theme.glass_glow, radius=22)
        surface.pack(fill="both", expand=True, padx=12, pady=12)
        frame = ctk.CTkFrame(surface, fg_color="transparent")
        frame.pack(fill="both", expand=True, padx=16, pady=10)
        frame.grid_columnconfigure(0, weight=1)
        frame.grid_rowconfigure(2, weight=1)

        heading = ctk.CTkLabel(
            frame,
            text=text,
            justify="left",
            anchor="w",
            wraplength=355,
            font=(theme.ui_font_family, 15, "bold"),
            text_color=theme.text_primary,
        )
        heading.grid(row=0, column=0, sticky="ew", pady=(0, 10))
        fit_ctk_label(heading, frame)

        ctk.CTkLabel(
            frame, text=t("update.notes_title"), anchor="w",
            font=(theme.ui_font_family, 12, "bold"), text_color=theme.text_primary,
        ).grid(row=1, column=0, sticky="ew", pady=(0, 3))
        if notes:
            details = ctk.CTkTextbox(
                frame, height=150, wrap="word", border_width=1, corner_radius=12,
                fg_color=theme.field_bg, border_color=theme.glass_edge,
                text_color=theme.text_primary, font=(theme.ui_font_family, 13),
            )
            details.insert("1.0", notes)
            details.configure(state="disabled")
            details.grid(row=2, column=0, sticky="nsew")
        else:
            ctk.CTkLabel(
                frame, text=t("update.notes_empty"), anchor="w",
                font=(theme.ui_font_family, 12), text_color=theme.text_secondary,
            ).grid(row=2, column=0, sticky="new")

        status_label = ctk.CTkLabel(
            frame, text="" if asset else t("update.install_unavailable"),
            justify="left", anchor="w", wraplength=355,
            height=22,
            font=(theme.ui_font_family, 11), text_color=theme.text_secondary,
        )
        status_label.grid(row=3, column=0, sticky="ew", pady=(5, 6))
        fit_ctk_label(status_label, frame)

        row = ctk.CTkFrame(frame, fg_color="transparent")
        row.grid(row=4, column=0, sticky="ew")

        btns: list = []

        def _set_status(msg: str) -> None:
            root.after(0, lambda: status_label.configure(text=msg))

        def _close() -> None:
            root.destroy()
            done.set()

        def _resume_controls():
            for button in btns:
                button.configure(state="normal")
            root.protocol("WM_DELETE_WINDOW", _close)

        def _on_update() -> None:
            root.attributes("-topmost", False)
            for b in btns:
                b.configure(state="disabled")
            root.protocol("WM_DELETE_WINDOW", lambda: None)
            def _run():
                try:
                    _perform_update(asset, set_status=_set_status)
                finally:
                    root.after(0, _resume_controls)
            threading.Thread(target=_run, daemon=True).start()

        btn_cl = create_action_button(
            ctk, row, theme, text=t("button.close"), width=96, height=36, command=_close,
        )
        btn_cl.pack(side="right")
        btns.append(btn_cl)
        if asset:
            btn_upd = create_action_button(
                ctk, row, theme, primary=True, text=t("button.update"),
                width=96, height=36, command=_on_update,
            )
            btn_upd.pack(side="right", padx=(0, 8))
            btns.append(btn_upd)

        root.protocol("WM_DELETE_WINDOW", _close)
        place_toplevel(root, width, height, minimum=(380, 300) if notes else None)
        present_ctk_dialog(root, controls=tuple(btns))

    ctk_run_dialog(_build)


def _restart_blocked():
    return _exiting or _installing_update


def _perform_update(asset: dict, set_status=None, *, automatic=False) -> None:
    global _installing_update
    if not _update_install_lock.acquire(blocking=False):
        if set_status:
            set_status(t("dashboard.update_progress_busy"))
        return

    restarting = False
    pending_stop = None
    recovery_started = False

    def _step(msg: str) -> None:
        log.info("Update: %s", msg)
        if set_status:
            set_status(msg)

    def _check_cancelled():
        if _exiting or (automatic and (not _config.get("check_updates", True)
                                     or not _config.get("auto_install_updates", True))):
            raise RuntimeError("Update was cancelled before installation")

    def _before_install(run_id):
        global _installing_update
        from utils import update_progress

        waiting = False
        while True:
            with _settings_condition:
                _check_cancelled()
                if not _settings_opening and _settings_window is None:
                    _installing_update = True
                    return
                if waiting:
                    _settings_condition.wait(timeout=.25)
                    continue
            # The Tk thread needs this condition to close the editor.
            waiting = True
            update_progress.set_phase(run_id, "waiting_settings")
            _step(t("dashboard.update_progress_waiting_settings"))

    def _before_restart() -> None:
        nonlocal restarting, pending_stop
        _check_cancelled()
        _step(t("update.restarting"))
        stopped, pending_stop = stop_proxy_for_update()
        if not stopped:
            raise TimeoutError("The proxy did not stop; the update was cancelled")
        restarting = True
        release_lock()
        _release_win_mutex()

    def _recover() -> None:
        try:
            recover_proxy_after_update_stop(pending_stop, _config, _show_error, lambda: _exiting)
        finally:
            _update_install_lock.release()

    try:
        _step(t("update.downloading"))
        apply_update(asset, _before_restart, before_install=_before_install)
    except Exception as exc:
        log.exception("Update failed")
        if pending_stop is not None and not _exiting:
            # The installer has cancelled the transaction. Preserve ownership
            # and wait off the UI thread for the interrupted shutdown to finish.
            threading.Thread(target=_recover, daemon=True, name="update-recovery").start()
            recovery_started = True
        elif restarting and not _exiting:
            mutex = _acquire_win_mutex()
            if mutex is True or mutex is None and acquire_lock():
                start_proxy(_config, _show_error)
        status = get_status()
        if status.get("installer") == "rejected" and status.get("latest") == asset.get("version"):
            msg = installer_message(status)
        else:
            msg = t("update.error", msg=exc)
        if set_status:
            set_status(msg)
        elif not automatic:
            _show_error(msg)
    else:
        os._exit(0)
    finally:
        with _settings_condition:
            _installing_update = False
        if not recovery_started:
            _update_install_lock.release()


def _trigger_update_flow(icon=None, item=None, *, automatic=False) -> None:
    """Install an offered update unattended or open its manual update dialog."""
    if not _update_flow_lock.acquire(blocking=False):
        return

    def _show() -> None:
        try:
            if _exiting:
                return
            st = get_status()
            if not st.get("has_update"):
                return
            if _tray_icon is not None:
                _tray_icon.menu = _build_menu()
            ver = st.get("latest") or "?"
            asset = find_asset(asset_name(), status=st) if IS_FROZEN else None

            if automatic:
                if asset is None:
                    log.warning("Automatic update has no verified asset for this build")
                elif _config.get("check_updates", True) and _config.get("auto_install_updates", True):
                    _perform_update(asset, automatic=True)
                return

            update_ctk_form(
                installer_message(st) or t("update.available", version=ver),
                asset=asset,
                notes=st.get("notes", ""),
            )
        except Exception as exc:
            log.warning("Update flow failed: %s", repr(exc))
        finally:
            _update_flow_lock.release()

    threading.Thread(target=_show, daemon=True, name="manual-update").start()


# autostart (registry)

_RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"


def _supports_autostart() -> bool:
    return IS_FROZEN


def _autostart_command() -> str:
    return f'"{sys.executable}" --autostart'


def is_autostart_enabled() -> bool:
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _RUN_KEY, 0, winreg.KEY_READ) as k:
            val, _ = winreg.QueryValueEx(k, APP_NAME)
        return _owns_autostart(val)
    except (FileNotFoundError, OSError):
        return False


def _owns_autostart(value) -> bool:
    return str(value).strip() in (_autostart_command(), f'"{sys.executable}"')


def set_autostart_enabled(enabled: bool) -> None:
    try:
        if enabled:
            with winreg.CreateKey(winreg.HKEY_CURRENT_USER, _RUN_KEY) as k:
                winreg.SetValueEx(k, APP_NAME, 0, winreg.REG_SZ, _autostart_command())
        else:
            try:
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _RUN_KEY, 0,
                                    winreg.KEY_QUERY_VALUE | winreg.KEY_SET_VALUE) as k:
                    value, kind = winreg.QueryValueEx(k, APP_NAME)
                    if kind == winreg.REG_SZ and _owns_autostart(value):
                        winreg.DeleteValue(k, APP_NAME)
            except FileNotFoundError:
                pass
    except OSError as exc:
        log.error("Failed to update autostart: %s", exc)
        _show_error(
            t("dialog.autostart_fail", error=exc)
        )


def _migrate_autostart_command() -> None:
    """Mark our existing startup entry as background-only; never enable a new one."""
    if not _supports_autostart():
        return
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _RUN_KEY, 0,
                            winreg.KEY_QUERY_VALUE | winreg.KEY_SET_VALUE) as key:
            value, kind = winreg.QueryValueEx(key, APP_NAME)
            if kind == winreg.REG_SZ and str(value).strip() == f'"{sys.executable}"':
                winreg.SetValueEx(key, APP_NAME, 0, winreg.REG_SZ, _autostart_command())
    except FileNotFoundError:
        pass
    except OSError:
        log.warning("Could not migrate the existing autostart command")


def _activate_existing_dashboard() -> None:
    if not _exiting:
        log.info("Opening dashboard from another launch")
        _on_show_dashboard()


# tray callbacks

def _on_open_in_telegram(icon=None, item=None) -> None:
    url = tg_proxy_url(connection_config(_config))
    log.info("Opening proxy link in Telegram")
    try:
        os.startfile(url)
        return
    except OSError:
        log.info("Windows could not open the Telegram link")
    if pyperclip is None:
        _show_error(t("dialog.open_tg_unavailable"))
        return
    try:
        pyperclip.copy(url)
    except Exception as exc:
        log.warning("Clipboard copy failed (%s)", type(exc).__name__)
        _show_error(t("dialog.open_tg_unavailable"))
    else:
        _show_info(t("dialog.open_tg_fail_clipboard"))


def _on_copy_link(icon=None, item=None) -> None:
    url = tg_proxy_url(connection_config(_config))
    log.info("Copying proxy link to clipboard")
    if pyperclip is None:
        _show_error(t("dialog.pyperclip_missing"))
        return
    try:
        pyperclip.copy(url)
    except Exception as exc:
        log.warning("Clipboard copy failed (%s)", type(exc).__name__)
        _show_error(t("dialog.copy_fail"))


def _on_restart(icon=None, item=None) -> None:
    threading.Thread(
        target=lambda: restart_proxy(_config, _show_error, is_exiting=_restart_blocked), daemon=True
    ).start()


def _on_edit_config(icon=None, item=None, *, initial_page="connection") -> None:
    threading.Thread(target=_edit_config_dialog, kwargs={"initial_page": initial_page},
                     daemon=True).start()


def _refresh_icons() -> None:
    from ui.ctk_theme import refresh_window_icons
    refresh_window_icons()
    if _tray_icon is not None:
        _tray_icon.icon = load_icon()


def _on_show_dashboard(icon=None, item=None, *, show_logs=False) -> None:
    def _show() -> None:
        if not ensure_ctk_thread(ctk, _config.get("appearance", "auto")):
            _show_error(t("dialog.ctk_missing"))
            return

        def _build(done: threading.Event) -> None:
            global _dashboard_window, _dashboard_view, _dashboard_opening, _dashboard_logs_requested
            if _dashboard_opening:
                # Widget construction can pump nested Tk events. Reserve the
                # in-progress dashboard before creating any widgets.
                _dashboard_logs_requested |= show_logs
                done.set()
                return
            if _window_exists(_dashboard_window):
                _dashboard_window.deiconify()
                _dashboard_window.lift()
                _dashboard_window.focus_force()
                if show_logs and _dashboard_view is not None:
                    _dashboard_view.show_logs()
                done.set()
                return
            _dashboard_opening = True
            _dashboard_logs_requested = show_logs
            root = None
            try:
                theme = ctk_theme_for_platform()
                root = create_hidden_ctk_toplevel(ctk, theme)
                install_window_icon(root)
                view = build_dashboard(
                    ctk, root, theme, _config, running=proxy_running, listener_ready=proxy_listener_ready,
                    on_telegram=_on_open_in_telegram,
                    on_settings=_on_edit_config,
                    on_restart=_on_restart,
                    on_stop=stop_proxy,
                    on_copy=_on_copy_link,
                    on_update=_trigger_update_flow,
                    on_routes=lambda: _on_edit_config(initial_page="routes"),
                    get_diagnostics_snapshot=lambda: diagnostics_snapshot(_config),
                    get_connection_config=lambda: connection_config(_config),
                    restart_pending=restart_pending,
                    config_path=str(CONFIG_FILE),
                    persist_appearance=save_config,
                    on_icon_change=_refresh_icons,
                    on_close=lambda: _dashboard_closed(done),
                )
                if _dashboard_logs_requested:
                    view.show_logs()
                page_control = view.log_viewer.search_entry if view.logs_visible else view.telegram_button
                map_ctk_toplevel(root, controls=(view.overview_button, page_control))
            except Exception:
                log.exception("Dashboard construction failed")
                if root is not None:
                    try:
                        root.destroy()
                    except Exception as exc:
                        log.warning("Could not close incomplete dashboard (%s)", type(exc).__name__)
                _dashboard_window = None
                _dashboard_view = None
                done.set()
                _show_error(t("dialog.dashboard_failed"))
                return
            finally:
                _dashboard_opening = False
                _dashboard_logs_requested = False
            _dashboard_window = root
            _dashboard_view = view
            log.info("Dashboard ready")

        ctk_run_dialog(_build)

    threading.Thread(target=_show, daemon=True, name="dashboard-window").start()


def _on_open_logs(icon=None, item=None) -> None:
    _on_show_dashboard(show_logs=True)


def _release_tray_windows() -> None:
    global _dashboard_view, _dashboard_window, _settings_window, _settings_widgets
    with _settings_condition:
        _dashboard_view = _dashboard_window = _settings_window = _settings_widgets = None
        _settings_condition.notify_all()


def _on_exit(icon=None, item=None) -> None:
    global _exiting
    if _exiting:
        os._exit(0)
        return
    _exiting = True
    log.info("User requested exit")
    quit_ctk(_release_tray_windows)
    threading.Thread(target=lambda: (time.sleep(3), os._exit(0)), daemon=True, name="force-exit").start()
    if icon:
        icon.stop()


# settings dialog

def _edit_config_dialog(*, initial_page="connection") -> None:
    if not ensure_ctk_thread(ctk, _config.get("appearance", "auto")):
        _show_error(t("dialog.ctk_missing"))
        return

    def _build(done: threading.Event) -> None:
        global _settings_window, _settings_widgets, _settings_opening, _settings_requested_page
        if _settings_opening:
            if initial_page == "routes":
                _settings_requested_page = "routes"
            done.set()
            return
        if _window_exists(_settings_window):
            present_ctk_dialog(_settings_window, owner=_dashboard_window)
            navigate = getattr(_settings_widgets, "select_page", None)
            if initial_page == "routes" and navigate is not None:
                navigate("routes")
            done.set()
            return
        with _settings_condition:
            if _installing_update:
                done.set()
                return
            _settings_opening = True
        _settings_requested_page = initial_page
        root = None
        try:
            # Capture values only after reserving the single editor. Parallel
            # forms with old values could overwrite a later saved configuration.
            cfg = dict(_config)
            cfg["autostart"] = is_autostart_enabled()
            theme = ctk_theme_for_platform()
            w, h = CONFIG_DIALOG_SIZE
            root = create_ctk_toplevel(
                ctk, title=t("app.settings_title"), width=w, height=h, theme=theme,
                topmost=False, resizable=True, defer_show=True,
            )
            fpx, fpy = CONFIG_DIALOG_FRAME_PAD
            frame = main_content_frame(ctk, root, theme, padx=fpx, pady=fpy)
            scroll, footer = tray_settings_scroll_and_footer(ctk, frame, theme)

            def _refresh_tray_menu() -> None:
                if _tray_icon is not None:
                    _tray_icon.menu = _build_menu()

            widgets = install_tray_config_form(
                ctk, scroll, theme, cfg, DEFAULT_CONFIG,
                show_autostart=_supports_autostart(),
                autostart_value=cfg.get("autostart", False),
                on_update_click=_trigger_update_flow,
                initial_page=initial_page,
            )

            def _editor_closed(event=None) -> None:
                global _settings_window, _settings_widgets
                if event is not None and event.widget is not root:
                    return
                with _settings_condition:
                    if _settings_window is root:
                        _settings_window = _settings_widgets = None
                        _settings_condition.notify_all()
                done.set()

            def _finish() -> None:
                try:
                    root.destroy()
                finally:
                    _editor_closed()

            dialog = SettingsDialog(
                ctk=ctk, root=root, widgets=widgets, config=_config,
                defaults=DEFAULT_CONFIG, persist=save_config,
                refresh_menu=_refresh_tray_menu, finish=_finish,
                restart=lambda config: restart_proxy(config, _show_error, is_exiting=_restart_blocked),
                include_autostart=_supports_autostart(),
                apply_autostart=set_autostart_enabled if _supports_autostart() else None,
                read_autostart=is_autostart_enabled if _supports_autostart() else None,
            )
            root.protocol("WM_DELETE_WINDOW", dialog.cancel)
            root.bind("<Destroy>", _editor_closed, add="+")
            buttons = install_tray_config_buttons(
                ctk, footer, theme, on_save=dialog.save, on_cancel=dialog.cancel, busy_var=widgets.helper_busy_var,
            )
            _settings_window, _settings_widgets = root, widgets
            navigate = getattr(widgets, "select_page", None)
            if _settings_requested_page == "routes" and navigate is not None:
                navigate("routes")
            place_toplevel(root, w, h, minimum=(560, 560), owner=_dashboard_window)
            present_ctk_dialog(root, owner=_dashboard_window, controls=buttons)
        except Exception as exc:
            log.error("Settings dialog construction failed (%s)", type(exc).__name__)
            if root is not None:
                try:
                    root.destroy()
                except Exception:
                    pass
            _settings_window = _settings_widgets = None
            done.set()
            _show_error(t("dialog.settings_failed"))
        finally:
            with _settings_condition:
                _settings_opening = False
                _settings_condition.notify_all()
            _settings_requested_page = None

    ctk_run_dialog(_build)


# first run

def _show_first_run() -> None:
    ensure_dirs()
    if FIRST_RUN_MARKER.exists():
        return
    if not ensure_ctk_thread(ctk, _config.get("appearance", "auto")):
        FIRST_RUN_MARKER.touch()
        return

    host = _config.get("host", DEFAULT_CONFIG["host"])
    port = _config.get("port", DEFAULT_CONFIG["port"])
    secret = _config.get("secret", DEFAULT_CONFIG["secret"])

    def _build(done: threading.Event) -> None:
        theme = ctk_theme_for_platform()
        w, h = FIRST_RUN_SIZE
        root = create_ctk_toplevel(
            ctk, title=t("app.name"), width=w, height=h, theme=theme,
            topmost=False, defer_show=True,
        )

        def on_done(open_tg: bool) -> None:
            FIRST_RUN_MARKER.touch()
            root.destroy()
            done.set()
            if open_tg:
                _on_open_in_telegram()

        populate_first_run_window(ctk, root, theme, host=host, port=port, secret=secret, on_done=on_done,
                                  listener_ready=proxy_listener_ready, running=proxy_running)
        place_toplevel(root, w, h)
        present_ctk_dialog(root)

    ctk_run_dialog(_build)


# tray menu

def _build_menu():
    if pystray is None:
        return None
    def telegram_item(_item):
        cfg = connection_config(_config)
        host = get_link_host(cfg.get("host", DEFAULT_CONFIG["host"]))
        return t("tray.open_telegram", host=host, port=cfg.get("port", DEFAULT_CONFIG["port"]))

    items = [
        pystray.MenuItem(t("tray.dashboard"), _on_show_dashboard, default=True),
        pystray.MenuItem(telegram_item, _on_open_in_telegram),
        pystray.MenuItem(t("tray.copy_link"), _on_copy_link),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem(t("tray.restart"), _on_restart),
        pystray.MenuItem(t("tray.settings"), _on_edit_config),
        pystray.MenuItem(t("tray.logs"), _on_open_logs),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem(t("tray.exit"), _on_exit),
    ]

    st = get_status()
    if st.get("has_update"):
        items[-2:-2] = [
            pystray.Menu.SEPARATOR,
            pystray.MenuItem(
                t("tray.update", current=__version__, new=st.get("latest") or "?"),
                _trigger_update_flow,
            )
        ]
    return pystray.Menu(*items)


# entry point

STARTUP_ACK_TIMEOUT = 30.0
_startup_ack_lock = threading.Lock()
_startup_ack_thread = None


def _acknowledge_when_proxy_ready():
    """Keep Tk/tray startup responsive while waiting for local-listener health."""
    global _startup_ack_thread
    if not update_ack_pending():
        return None
    with _startup_ack_lock:
        if _startup_ack_thread is not None and _startup_ack_thread.is_alive():
            return _startup_ack_thread

        def wait_ready():
            deadline = time.monotonic() + STARTUP_ACK_TIMEOUT
            while not _exiting and time.monotonic() < deadline:
                if proxy_listener_ready():
                    acknowledge_update()
                    return
                if not proxy_running():
                    break  # Initialization failed; the existing helper owns rollback.
                time.sleep(.05)
            log.warning("Updated proxy did not confirm a ready listener; startup ACK withheld")

        _startup_ack_thread = threading.Thread(target=wait_ready, daemon=True, name="update-startup-health")
        _startup_ack_thread.start()
        return _startup_ack_thread

def run_tray() -> None:
    global _tray_icon, _config

    try:
        _config = load_config()
    except OSError as exc:
        log.error("Could not load and preserve the proxy configuration (%s)", type(exc).__name__)
        _show_error(t("error.runtime_config"))
        return
    set_design(_config.get("design"))
    if Image is not None:
        from ui.branding import set_app_icon
        set_app_icon(_config.get("app_icon", "emerald"))
    _migrate_autostart_command()

    if is_windows_dark_theme():
        apply_windows_dark_theme()

    bootstrap(_config)

    start_proxy(_config, _show_error)
    # The installer restarts the app to confirm listener health, including
    # on rollback. A new check there could immediately retry a failed update.
    pending_ack = update_ack_pending()
    if not pending_ack:
        check_update_async(
            _config, lambda: _exiting,
            lambda version, url: _trigger_update_flow(automatic=bool(_config.get("auto_install_updates", True))),
            interval=None,
        )

    if pystray is None or Image is None or ctk is None:
        log.error("pystray, Pillow or customtkinter not installed; running in console mode")
        _acknowledge_when_proxy_ready()
        try:
            while True:
                time.sleep(1)
        except KeyboardInterrupt:
            stop_proxy()
        return

    # A missing first-run marker must not block sign-in or the installer's
    # startup acknowledgement. Leave both prompts for a manual launch.
    if not pending_ack and "--autostart" not in sys.argv:
        _show_first_run()
        check_ipv6_warning(_show_info)

    _tray_icon = pystray.Icon(APP_NAME, load_icon(), t("app.name"), menu=_build_menu())
    log.info("Tray icon running")
    if "--dashboard" in sys.argv:
        _on_show_dashboard()
    def _tray_ready(icon):
        icon.visible = True
        if _instance_activation is not None:
            _instance_activation.start(_activate_existing_dashboard)
        _acknowledge_when_proxy_ready()

    _tray_icon.run(setup=_tray_ready)

    stop_proxy()
    log.info("Tray app exited")


def main() -> None:
    global _instance_activation, _exiting
    if (mutex_result := _acquire_win_mutex()) is False or mutex_result is None and not acquire_lock():
        # Background sign-in startup must never interrupt the desktop.
        if "--autostart" not in sys.argv:
            try:
                activated = request_activation(_ACTIVATION_EVENT)
            except OSError:
                activated = False
            if not activated:
                # Compatibility with a running instance that has no activation event.
                _show_info(t("dialog.already_running"), os.path.basename(sys.argv[0]))
        return

    try:
        try:
            # Keep early activation requests until proxy/tray initialization ends.
            _instance_activation = InstanceActivation(_ACTIVATION_EVENT)
        except OSError:
            log.warning("Could not create the dashboard activation event")
        run_tray()
    finally:
        _exiting = True
        try:
            if _instance_activation is not None:
                _instance_activation.close()
        finally:
            _instance_activation = None
            release_lock()
            _release_win_mutex()


if __name__ == "__main__":
    main()
