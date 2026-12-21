"""Manual release checks in the sidebar, independent of startup preferences."""
from __future__ import annotations

import logging
import sys
import threading
from tkinter import TclError

from proxy import __version__
from proxy.project import REPOSITORY
from proxy.utils import human_bytes
from ui.glass import glass
from ui.background_task import BackgroundTask
from ui.ctk_theme import enable_ctk_button_keyboard
from ui.i18n import get_language, t
from ui.icons import icon_image
from ui.external_links import open_release_page
from utils import update_check, update_progress
from utils.windows_update import asset_name


log = logging.getLogger("tg-ws-tray")


def installer_message(status):
    """Keep availability separate from permission to install the executable."""
    reason = status.get("installer")
    if reason in {"pending", "unavailable", "rejected", "error"}:
        return t(f"updates.installer_{reason}", version=status.get("latest") or "?")
    return ""


def start_manual_check(task, complete, finish):
    """The worker owns the retry even if its window closes during discovery."""
    pending = threading.Event()

    def work(cancel):
        try:
            retry = update_check.run_check(__version__)
            if isinstance(retry, update_check.ManifestRetry):
                pending.set()
                retry.run(cancel)
            return update_check.get_status()
        except Exception as exc:
            log.warning("Manual update check failed (%s)", type(exc).__name__)
            return {"checked": True, "error": True, "has_update": False}

    def show_pending():
        if pending.is_set():
            pending.clear()
            complete(update_check.get_status())
            finish()

    task.start(work, complete, finish, cancellable=True, on_poll=show_pending)


class SidebarUpdates:
    def __init__(self, ctk, parent, theme, *, on_update=None, width=142):
        self.theme, self.on_update = theme, on_update
        self.width = width
        self.task = BackgroundTask(parent.winfo_toplevel())
        self._checking = False
        self._installable = False
        self._language = get_language()
        self._snapshot = update_check.get_status()
        self._seen_state = self._snapshot
        self._progress = update_progress.get_progress()
        self._animating = False
        self._closed = False
        parent.winfo_toplevel().bind("<Destroy>", self._on_destroy, add="+")
        self.build_widgets(ctk, parent, theme)

    def build_widgets(self, ctk, parent, theme):
        """Keep the live update task when the sidebar is recolored."""
        self.theme = theme
        self.frame = ctk.CTkFrame(parent, fg_color="transparent", corner_radius=0)
        self.button = glass(ctk.CTkButton)(
            self.frame, text="", height=40 if self.width >= 176 else 48, width=self.width, corner_radius=11,
            font=(theme.ui_font_family, 12, "bold"),
            fg_color=theme.surface_alt, hover_color=theme.field_hover,
            border_width=1, border_color=theme.glass_edge,
            text_color=theme.text_primary, text_color_disabled=theme.text_muted,
            image=icon_image("restart", theme, 16),
            command=self.check,
        )
        self.button.pack(fill="x")
        enable_ctk_button_keyboard(self.button, focus_color=theme.accent)
        self.source = ctk.CTkLabel(
            self.frame, text=REPOSITORY, height=18,
            font=(theme.ui_font_family, 12), text_color=theme.text_muted,
        )
        self.source.pack(fill="x", pady=(10, 0))
        self.status = ctk.CTkLabel(
            self.frame, text="", width=1, justify="center", wraplength=self.width - 4,
            height=1, font=(theme.ui_font_family, 12), text_color=theme.text_secondary,
        )
        self.status.pack(fill="x", pady=(4, 0))
        self.progress_frame = ctk.CTkFrame(self.frame, fg_color="transparent", corner_radius=0)
        self.progress_bar = ctk.CTkProgressBar(
            self.progress_frame, width=self.width, height=5, corner_radius=3,
            fg_color=theme.field_bg, progress_color=theme.accent,
            mode="determinate", indeterminate_speed=0.8,
        )
        self.progress_bar.pack(fill="x", pady=(5, 0))
        self.progress_details = ctk.CTkLabel(
            self.progress_frame, text="", width=1, height=1, justify="center", wraplength=self.width,
            font=(theme.ui_font_family, 13, "bold"), text_color=theme.text_primary,
        )
        self.progress_details.pack(fill="x", pady=(6, 0))
        self.progress_bar.bind("<Destroy>", self._stop_animation, add="+")
        self.action = glass(ctk.CTkButton, primary=True)(
            self.frame, text="", height=36, width=self.width, corner_radius=10,
            fg_color=theme.accent_fill, hover_color=theme.accent_hover,
            text_color=theme.on_accent, text_color_disabled=theme.on_accent_disabled,
            font=(theme.ui_font_family, 12, "bold"), command=self.open_update,
        )
        enable_ctk_button_keyboard(self.action, focus_color=theme.text_primary)
        self._render()

    def check(self):
        if self.task.closed or self._closed or self.task.running:
            return
        self._progress = update_progress.get_progress()
        if self._progress["active"]:
            self._render()
            return
        update_progress.clear_finished()
        self._checking = True
        self._render()

        def complete(result):
            self._snapshot = result
            self._seen_state = update_check.get_status() if result.get("error") else result

        def finish():
            self._checking = False
            self._render()

        start_manual_check(self.task, complete, finish)

    def _render(self):
        if self.task.closed or self._closed:
            return
        self._progress = update_progress.get_progress()
        active = self._progress["active"]
        theme, result = self.theme, self._snapshot
        idle = "button.check_updates" if self.width >= 176 else "dashboard.check_updates"
        self.button.configure(
            text=t("dashboard.update_progress_busy" if active else
                   "dashboard.update_checking" if self._checking else idle),
            state="disabled" if self._checking or self.task.running or active else "normal",
        )
        self.action.configure(state="disabled" if self._checking or active else "normal")
        self.action.pack_forget()
        self.progress_frame.pack_forget()
        if active:
            self._render_progress()
            return
        self._stop_animation()
        message = installer_message(result)
        if message and not self._checking:
            reason = result["installer"]
            color = theme.danger if reason in {"rejected", "error"} else theme.text_secondary
            self.status.configure(text=message, text_color=color)
            if reason == "unavailable":
                self._render_action()
                self.action.pack(fill="x", pady=(4, 0))
            return
        if self._progress["phase"] == "failed" and not self._checking:
            key, color = "dashboard.update_progress_failed", theme.danger
            if result.get("has_update") and result.get("latest"):
                self._render_action(retry=True)
                self.action.pack(fill="x", pady=(4, 0))
        elif self._checking:
            key, color = "dashboard.update_wait", theme.text_secondary
        elif result.get("error"):
            key, color = (("dashboard.update_no_release", theme.text_secondary)
                          if result.get("http_status") == 404
                          else ("dashboard.update_error", theme.danger))
        elif not result.get("checked"):
            key, color = "dashboard.update_hint", theme.text_muted
        elif result.get("github_result") == "no_public_release" and not result.get("latest"):
            key, color = "dashboard.update_no_release", theme.text_secondary
        elif result.get("has_update") and result.get("latest"):
            key, color = "dashboard.update_available", theme.accent
            self._render_action()
            self.action.pack(fill="x", pady=(4, 0))
        elif result.get("ahead_of_release"):
            key, color = "dashboard.update_ahead", theme.text_secondary
        else:
            key, color = "dashboard.update_current", theme.success
        self.status.configure(text=t(key, version=result.get("latest", "")), text_color=color)

    def _render_action(self, *, retry=False):
        # Match the Windows update flow: a source checkout or a release without
        # a verified compatible EXE can only show the release page.
        name = asset_name()
        self._installable = installable = (self.on_update is not None and getattr(sys, "frozen", False)
                                          and name is not None
                                          and update_check.find_asset(name, status=self._snapshot) is not None)
        if installable:
            key = "dashboard.update_progress_retry" if retry else "dashboard.open_update"
        else:
            key = "dashboard.update_release_page"
        self.action.configure(
            text=t(key), image=icon_image("download" if installable else "globe",
                                        self.theme, 16, color="on_accent"),
        )

    def _render_progress(self):
        progress = self._progress
        phase = progress["phase"]
        if phase not in {"preparing", "downloading", "verifying", "waiting_settings", "starting_installer", "restarting"}:
            phase = "preparing"
        self.status.configure(text=t(f"dashboard.update_progress_{phase}"), text_color=self.theme.accent)
        self.progress_frame.pack(fill="x", pady=(3, 0))
        downloaded, total = progress["downloaded"], progress["total"]
        known = total is not None and total > 0
        if known:
            percent = min(100, max(0, int(downloaded * 100 / total)))
            text = t("dashboard.update_progress_known", percent=percent,
                     downloaded=human_bytes(downloaded), total=human_bytes(total))
        else:
            text = t("dashboard.update_progress_unknown", downloaded=human_bytes(downloaded))
        self.progress_details.configure(text=text)
        if known and phase in {"downloading", "verifying"}:
            self._stop_animation()
            self.progress_bar.configure(mode="determinate")
            self.progress_bar.set(min(1.0, max(0.0, downloaded / total)))
        else:
            self.progress_bar.configure(mode="indeterminate")
            if not self._animating:
                self._animating = True
                self.progress_bar.start()

    def _stop_animation(self, _event=None):
        if self._animating:
            try:
                self.progress_bar.stop()
            except TclError:
                pass
            self._animating = False

    def _on_destroy(self, event):
        if event.widget is self.task.owner:
            self._closed = True
            self._stop_animation()

    def refresh(self):
        if self.task.closed or self._closed:
            return
        language_changed = self._language != get_language()
        self._language = get_language()
        current = update_check.get_status()
        progress_changed = self._progress != update_progress.get_progress()
        if not self._checking and current != self._seen_state:
            self._snapshot = current
            self._seen_state = current
            self._render()
        elif language_changed or progress_changed:
            self._render()

    def open_update(self):
        if self._checking or self.task.closed or self._closed or not self._snapshot.get("has_update"):
            return
        if self._snapshot.get("installer") in {"pending", "rejected", "error"}:
            return
        self._progress = update_progress.get_progress()
        if self._progress["active"]:
            self._render()
            return
        update_progress.clear_finished()
        if self.on_update is not None and self._installable:
            self.on_update()
        else:
            open_release_page(self._snapshot.get("html_url") or update_check.RELEASES_PAGE_URL,
                              parent=self.task.owner)
