from __future__ import annotations

import sys
import tkinter
import logging
from dataclasses import dataclass
from pathlib import Path
from time import monotonic
from typing import Any, Callable, Optional, Tuple

_tk_variable_del_guard_installed = False
log = logging.getLogger(__name__)


def app_icon_path() -> Path:
    """Resolve the data asset from a PyInstaller bundle or the source tree."""
    bundle = getattr(sys, "_MEIPASS", None)
    base = Path(bundle) if bundle else Path(__file__).resolve().parents[1]
    return base / "icon.ico"


def install_window_icon(root: Any, *, default: bool = False) -> None:
    """Keep TG Proxy's icon after CTk's delayed Windows titlebar setup."""
    if sys.platform != "win32":
        return
    path = app_icon_path()
    if not path.is_file():
        log.warning("Application icon is missing: %s", path)
        return

    def apply_icon():
        try:
            if root.winfo_exists():
                if default:
                    root.iconbitmap(default=str(path))
                else:
                    root.iconbitmap(str(path))
                from utils.windows_identity import install_native_icons
                install_native_icons(root, path)
        except (tkinter.TclError, OSError) as exc:
            log.warning("Could not set application icon (%s)", type(exc).__name__)

    apply_icon()
    # CTkToplevel unconditionally installs its own icon after 200 ms.
    # Apply ours afterwards for every window, not only the hidden app root.
    pending = root.after(300, apply_icon)

    def cancel_pending(event):
        if event.widget is root:
            try:
                root.after_cancel(pending)
            except tkinter.TclError:
                pass

    root.bind("<Destroy>", cancel_pending, add="+")


def install_tkinter_variable_del_guard() -> None:
    global _tk_variable_del_guard_installed
    if _tk_variable_del_guard_installed:
        return
    _orig = tkinter.Variable.__del__

    def _safe_variable_del(self: Any, _orig: Any = _orig) -> None:
        try:
            _orig(self)
        except (RuntimeError, tkinter.TclError):
            pass

    tkinter.Variable.__del__ = _safe_variable_del  # type: ignore[assignment]
    _tk_variable_del_guard_installed = True

CONFIG_DIALOG_SIZE: Tuple[int, int] = (680, 680)
CONFIG_DIALOG_FRAME_PAD: Tuple[int, int] = (22, 18)
FIRST_RUN_SIZE: Tuple[int, int] = (600, 560)
FIRST_RUN_FRAME_PAD: Tuple[int, int] = (24, 20)


@dataclass(frozen=True)
class CtkTheme:
    """TG Proxy's shared light/dark palette. Pairs follow CTk appearance mode."""

    bg: tuple = ("#EEF2F1", "#141B1D")
    surface: tuple = ("#F7FAF9", "#20292B")
    surface_alt: tuple = ("#E7EFEB", "#2A3537")
    sidebar_bg: tuple = ("#E2EBE7", "#192527")
    field_bg: tuple = ("#F0F5F3", "#1B2527")
    field_border: tuple = ("#CDDBD5", "#3A4C4D")
    code_bg: tuple = ("#EAF1EE", "#182124")
    glass_edge: tuple = ("#D5E2DC", "#405253")
    glass_highlight: tuple = ("#FFFFFF", "#344749")
    glass_glow: tuple = ("#D9EEE5", "#263D3B")

    accent: tuple = ("#0B7364", "#7ADCC4")
    accent_hover: tuple = ("#095F54", "#96E6D1")
    accent_soft: tuple = ("#D7EDE4", "#29443E")
    on_accent: tuple = ("#FFFFFF", "#132D27")
    text_primary: tuple = ("#152927", "#EFF5F3")
    text_secondary: tuple = ("#4B635D", "#AEBFBA")
    text_muted: tuple = ("#586E67", "#91A7A1")

    success: tuple = ("#247C59", "#78D7AD")
    warning: tuple = ("#9C6E1E", "#E8BC6B")
    warning_bg: tuple = ("#FBF1DB", "#372F1E")
    danger: tuple = ("#B5544C", "#EA978D")

    ui_font_family: str = "Sans"
    mono_font_family: str = "Monospace"

    @property
    def tg_blue(self) -> tuple:
        """Compatibility alias for views using the previous palette name."""
        return self.accent

    @property
    def tg_blue_hover(self) -> tuple:
        return self.accent_hover

    @property
    def accent_text(self) -> tuple:
        return self.on_accent


def ctk_theme_for_platform() -> CtkTheme:
    if sys.platform == "win32":
        return CtkTheme(ui_font_family="Segoe UI", mono_font_family="Consolas")
    if sys.platform == "darwin":
        return CtkTheme(ui_font_family="Helvetica Neue", mono_font_family="Menlo")
    return CtkTheme()


_APPEARANCE_MODE_MAP = {"auto": "system", "light": "Light", "dark": "Dark"}


def apply_ctk_appearance(ctk: Any, mode: str = "auto") -> None:
    ctk.set_appearance_mode(_APPEARANCE_MODE_MAP.get(mode, "system"))
    _install_widget_theme(ctk, ctk_theme_for_platform())


def _install_widget_theme(ctk: Any, theme: CtkTheme) -> None:
    """Give unstyled CTk widgets the same palette as the custom views."""
    definitions = {
        "CTk": {"fg_color": theme.bg},
        "CTkToplevel": {"fg_color": theme.bg},
        "CTkFrame": {
            "corner_radius": 16, "fg_color": theme.surface,
            "top_fg_color": theme.surface_alt, "border_color": theme.glass_edge,
        },
        "CTkButton": {
            "corner_radius": 12, "fg_color": theme.accent,
            "hover_color": theme.accent_hover, "text_color": theme.on_accent,
            "border_color": theme.field_border, "text_color_disabled": theme.text_muted,
        },
        "CTkLabel": {"text_color": theme.text_primary},
        "CTkEntry": {
            "corner_radius": 10, "border_width": 1, "fg_color": theme.field_bg,
            "border_color": theme.field_border, "text_color": theme.text_primary,
            "placeholder_text_color": theme.text_muted,
        },
        "CTkCheckBox": {
            "corner_radius": 6, "border_width": 2, "fg_color": theme.accent,
            "hover_color": theme.accent_hover, "border_color": theme.field_border,
            "checkmark_color": theme.on_accent, "text_color": theme.text_primary,
            "text_color_disabled": theme.text_muted,
        },
        "CTkSwitch": {
            "fg_color": theme.field_border, "progress_color": theme.accent,
            "button_color": theme.surface, "button_hover_color": theme.surface_alt,
            "text_color": theme.text_primary, "text_color_disabled": theme.text_muted,
        },
        "CTkRadioButton": {
            "fg_color": theme.accent, "hover_color": theme.accent_hover,
            "border_color": theme.field_border, "text_color": theme.text_primary,
            "text_color_disabled": theme.text_muted,
        },
        "CTkProgressBar": {
            "fg_color": theme.field_border, "progress_color": theme.accent,
            "border_color": theme.field_border,
        },
        "CTkSlider": {
            "fg_color": theme.field_border, "progress_color": theme.accent,
            "button_color": theme.accent, "button_hover_color": theme.accent_hover,
        },
        "CTkOptionMenu": {
            "corner_radius": 10, "fg_color": theme.surface_alt,
            "button_color": theme.surface_alt, "button_hover_color": theme.field_border,
            "text_color": theme.text_primary, "text_color_disabled": theme.text_muted,
        },
        "CTkComboBox": {
            "corner_radius": 10, "border_width": 1, "fg_color": theme.field_bg,
            "border_color": theme.field_border, "button_color": theme.surface_alt,
            "button_hover_color": theme.field_border, "text_color": theme.text_primary,
            "text_color_disabled": theme.text_muted,
        },
        "CTkScrollbar": {
            "button_color": theme.field_border, "button_hover_color": theme.text_muted,
        },
        "CTkSegmentedButton": {
            "corner_radius": 14, "border_width": 4, "fg_color": theme.field_bg,
            "selected_color": theme.glass_glow, "selected_hover_color": theme.accent_soft,
            "unselected_color": theme.field_bg,
            "unselected_hover_color": theme.surface_alt,
            "text_color": theme.text_primary, "text_color_disabled": theme.text_muted,
        },
        "CTkTextbox": {
            "corner_radius": 12, "border_width": 1, "fg_color": theme.code_bg,
            "border_color": theme.field_border, "text_color": theme.text_primary,
            "scrollbar_button_color": theme.field_border,
            "scrollbar_button_hover_color": theme.text_muted,
        },
        "CTkScrollableFrame": {"label_fg_color": theme.surface_alt},
        "DropdownMenu": {
            "fg_color": theme.surface, "hover_color": theme.accent_soft,
            "text_color": theme.text_primary,
        },
        "CTkFont": {"family": theme.ui_font_family, "size": 13},
    }
    for widget, options in definitions.items():
        ctk.ThemeManager.theme[widget].update(options)


def glass_panel(
    ctk: Any, parent: Any, theme: CtkTheme, *,
    tint: Optional[tuple] = None, radius: int = 18, **options: Any,
) -> Any:
    """Make an appearance-aware, framed surface on any desktop Tk backend."""
    return ctk.CTkFrame(
        parent, fg_color=theme.surface if tint is None else tint, corner_radius=radius,
        border_width=1, border_color=theme.glass_edge, **options,
    )


def glass_highlight(ctk: Any, panel: Any, theme: CtkTheme, *, inset: int = 16) -> None:
    """Draw a short falloff in the upper rim without compositing desktop pixels."""
    from PIL import Image, ImageOps

    ramp = Image.frombytes("L", (160, 1), bytes(
        round(255 * max(0, 1 - abs(index / 159 - .31) / .31) ** 2)
        for index in range(160)
    ))
    fill = panel.cget("fg_color")
    image = ctk.CTkImage(
        light_image=ImageOps.colorize(ramp, fill[0], theme.glass_highlight[0]),
        dark_image=ImageOps.colorize(ramp, fill[1], theme.glass_highlight[1]),
        size=(1, 2),
    )
    line = ctk.CTkLabel(panel, text="", image=image, width=0, height=2)
    line.pack(fill="x", padx=inset, pady=(2, 0))

    def fit(event: Any) -> None:
        width = max(1, round(event.width / line._get_widget_scaling()))
        if image.cget("size") != (width, 2):
            image.configure(size=(width, 2))

    tkinter.Misc.bind(line, "<Configure>", fit, add="+")


def center_ctk_geometry(root: Any, width: int, height: int) -> None:
    sw = root.winfo_screenwidth()
    sh = root.winfo_screenheight()
    root.geometry(f"{width}x{height}+{(sw - width) // 2}+{(sh - height) // 2}")


def create_hidden_ctk_toplevel(ctk: Any, theme: CtkTheme) -> Any:
    window = ctk.CTkToplevel(fg_color=theme.bg)
    # CTk can process native events while constructing widgets and temporarily
    # withdraws the window to set its title bar. Keep it withdrawn until ready.
    window.withdraw()
    window._tg_initial_layout_pending = True
    return window


def map_ctk_toplevel(window: Any, *, controls: tuple = ()) -> None:
    if not getattr(window, "_tg_initial_layout_pending", False):
        window.deiconify()
        return
    window._tg_initial_layout_pending = False
    if sys.platform != "win32":
        window.update_idletasks()
        window.deiconify()
        return
    # Tk lays out some canvas children only after the wrapper is mapped.
    # Keep that initial layout pass transparent so it cannot flash on screen.
    opacity = window.attributes("-alpha")
    window.attributes("-alpha", 0.0)
    window.deiconify()
    app = window._root()
    deadline = monotonic() + 0.75

    def reveal():
        if window.winfo_exists():
            # Assigning a transient owner can recreate Tk's wrapper after CTk
            # styled the original HWND. Update the final caption without remapping.
            from utils.win32_theme import apply_windows_titlebar_theme
            apply_windows_titlebar_theme(window)
            window.attributes("-alpha", opacity)

    def wait_for_controls():
        if not window.winfo_exists():
            return
        if monotonic() < deadline and any(not widget.winfo_viewable() for widget in controls):
            app.after(10, wait_for_controls)
        else:
            app.after_idle(reveal)

    # Scrollable frames can map their contents several events after the wrapper.
    # Poll only during initial presentation, with a fallback for unmapped controls.
    app.after(0, wait_for_controls)


class _DialogPresentation:
    """Keep a modeless dialog above its live owner, without global topmost."""

    def __init__(self, window):
        self.window = window
        self.owner = self.pending = self.owner_pending = None
        self.owner_bindings = {}
        window.bind("<Destroy>", self._closed, add="+")

    def _detach_owner(self):
        if self.owner is not None:
            for sequence, binding in self.owner_bindings.items():
                try:
                    self.owner.unbind(sequence, binding)
                except tkinter.TclError:
                    pass
        self.owner, self.owner_bindings = None, {}
        if self.owner_pending is not None:
            try:
                self.window.after_cancel(self.owner_pending)
            except tkinter.TclError:
                pass
            self.owner_pending = None

    def _owner_mapped(self, event):
        if event.widget is self.owner and self.owner_pending is None:
            self.owner_pending = self.window.after(100, self._owner_settled)

    def _owner_settled(self):
        self.owner_pending = None
        try:
            if (self.owner is not None and self.owner.winfo_viewable()
                    and self.window.winfo_exists() and self.window.state() == "withdrawn"):
                # Appearance changes redraw both Windows titlebars. CTk may
                # capture the child's temporarily hidden state while redrawing
                # its owner, then leave it withdrawn after the owner remaps.
                # Restore visibility without stealing focus on a system theme change.
                self.window.deiconify()
        except tkinter.TclError:
            pass

    def _owner_closed(self, event):
        if event.widget is self.owner:
            # The windows are Tk siblings, so closing Overview must not destroy
            # an unsaved settings form. Remove only the WM ownership relation.
            try:
                self.window.transient("")
            except tkinter.TclError:
                pass
            self._detach_owner()

    def _closed(self, event):
        if event.widget is self.window:
            self._detach_owner()
            if self.pending is not None:
                try:
                    self.window.after_cancel(self.pending)
                except tkinter.TclError:
                    pass
                self.pending = None

    def present(self, owner, controls):
        self._detach_owner()
        try:
            if (owner is not None and owner is not self.window
                    and owner.tk is self.window.tk and owner.winfo_exists()
                    and owner.winfo_viewable()):
                self.window.transient(owner)
                self.owner = owner
                self.owner_bindings = {
                    "<Destroy>": owner.bind("<Destroy>", self._owner_closed, add="+"),
                    "<Map>": owner.bind("<Map>", self._owner_mapped, add="+"),
                }
            else:
                # A tray request must work even with Overview hidden/minimized.
                self.window.transient("")
            map_ctk_toplevel(self.window, controls=controls)
            self.window.lift()
            self.window.focus_force()
            if self.pending is not None:
                self.window.after_cancel(self.pending)
            self.pending = self.window.after(100, self._settled)
        except tkinter.TclError:
            self._detach_owner()

    def _settled(self):
        self.pending = None
        try:
            if (self.window.winfo_exists() and self.window.state() == "withdrawn"
                    and (self.owner is None or self.owner.winfo_viewable())):
                # A requested standalone tray dialog can undergo the same CTk
                # titlebar remap as an owned dialog. A missing owner must not
                # leave it hidden; a minimized live owner still stays respected.
                self.window.deiconify()
            if self.window.winfo_exists() and self.window.state() == "normal":
                # CTk's Windows titlebar redraw withdraws/remaps the window and
                # restores the previous focus. Activate after those callbacks,
                # and only once; do not make the dialog permanently topmost.
                self.window.lift()
                self.window.focus_force()
        except tkinter.TclError:
            pass


def present_ctk_dialog(window: Any, *, owner: Any = None, controls: tuple = ()) -> None:
    """Call on the Tk thread after constructing a dialog or on a repeat request."""
    presentation = getattr(window, "_tg_dialog_presentation", None)
    if presentation is None:
        presentation = _DialogPresentation(window)
        window._tg_dialog_presentation = presentation
    presentation.present(owner, controls)


def create_ctk_toplevel(
    ctk: Any,
    *,
    title: str,
    width: int,
    height: int,
    theme: CtkTheme,
    topmost: bool = True,
    resizable: bool = False,
    after_create: Optional[Callable[[Any], None]] = None,
    defer_show: bool = False,
) -> Any:
    root = (create_hidden_ctk_toplevel(ctk, theme) if defer_show
            else ctk.CTkToplevel(fg_color=theme.bg))
    install_window_icon(root)

    if sys.platform == "win32":
        def handle_ctrl_shortcut(event: Any) -> Optional[str]:
            shortcuts = {65: ("a", "<<SelectAll>>"), 67: ("c", "<<Copy>>"), 86: ("v", "<<Paste>>")}
            shortcut = shortcuts.get(event.keycode)
            if shortcut and event.keysym.lower() != shortcut[0] and not event.state & 0x20000:
                event.widget.event_generate(shortcut[1])
                return "break"
            return None

        root.bind("<Control-KeyPress>", handle_ctrl_shortcut, add="+")
        
    root.title(title)
    if defer_show:
        # Set the native style before the first map. CTk's override schedules
        # an additional withdraw/remap which can run just after presentation.
        tkinter.Wm.resizable(root, resizable, resizable)
    else:
        root.resizable(resizable, resizable)
        center_ctk_geometry(root, width, height)
    if topmost:
        root.attributes("-topmost", True)
    if not defer_show:
        root.lift()
        root.focus_force()
    if after_create:
        _after_id = root.after(300, lambda: after_create(root))
        _orig_destroy = root.destroy

        def _safe_destroy():
            try:
                root.after_cancel(_after_id)
            except Exception:
                pass
            _orig_destroy()

        root.destroy = _safe_destroy
    return root


def main_content_frame(
    ctk: Any,
    root: Any,
    theme: CtkTheme,
    *,
    padx: int,
    pady: int,
) -> Any:
    frame = ctk.CTkFrame(root, fg_color=theme.bg, corner_radius=0)
    frame.pack(fill="both", expand=True, padx=padx, pady=pady)
    return frame


def fit_ctk_label(label: Any, container: Any, *, inset: int = 0) -> None:
    """Keep a wrapped label within its actual content width at any DPI."""
    def fit(event: Any) -> None:
        width = max(80, int(event.width / label._get_widget_scaling()) - inset)
        if label.cget("wraplength") != width:
            label.configure(wraplength=width)

    tkinter.Misc.bind(container, "<Configure>", fit, add="+")


def enable_ctk_button_keyboard(
    button: Any, *, focus_color: tuple, action: Optional[Callable[[], None]] = None,
) -> None:
    """Add native Tab, Space and Enter behavior to CTk actions and toggles."""
    normal_border = button.cget("border_color")
    normal_width = button.cget("border_width")
    command = button.invoke if action is None else action

    def can_focus(_path: str) -> bool:
        return button.cget("state") != tkinter.DISABLED

    def activate(_event: Any = None) -> str:
        if can_focus(""):
            command()
        return "break"

    def focus_changed(focused: bool) -> None:
        try:
            if button.winfo_exists():
                button.configure(
                    border_color=focus_color if focused else normal_border,
                    border_width=max(1, normal_width) if focused else normal_width,
                )
        except tkinter.TclError:
            pass  # A queued focus change can outlive the button's native widgets.

    # CTk's binding surface is its canvas. Tk focus traversal needs its Frame.
    tkinter.Frame.configure(button, takefocus=button.register(can_focus))
    for sequence in ("<Return>", "<space>"):
        tkinter.Misc.bind(button, sequence, activate, add="+")
    # Tk may deliver a pending focus change without an Event during window teardown.
    tkinter.Misc.bind(button, "<FocusIn>", lambda _event=None: focus_changed(True), add="+")
    tkinter.Misc.bind(button, "<FocusOut>", lambda _event=None: focus_changed(False), add="+")
