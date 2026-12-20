from __future__ import annotations

import sys
import tkinter
import logging
import weakref
from dataclasses import dataclass, replace
from pathlib import Path
from time import monotonic
from typing import Any, Callable, Optional, Tuple

from ui.design import DESIGNS as DESIGNS, current_design, normalize_design, set_design as set_design
from ui.glass import glass

_tk_variable_del_guard_installed = False
log = logging.getLogger(__name__)
_icon_windows = weakref.WeakKeyDictionary()


def app_icon_path() -> Path:
    """Resolve the data asset from a PyInstaller bundle or the source tree."""
    from ui.branding import current_icon
    bundle = getattr(sys, "_MEIPASS", None)
    base = Path(bundle) if bundle else Path(__file__).resolve().parents[1]
    key = current_icon()
    if key != "emerald":
        variant = base / "ui" / "assets" / f"tg_proxy_{key}.ico"
        if variant.is_file():
            return variant
    return base / "icon.ico"


def refresh_window_icons() -> None:
    """Run on the Tk thread, including the hidden root used by new dialogs."""
    path = app_icon_path()
    for window, default in list(_icon_windows.items()):
        _apply_window_icon(window, path, default)


def _apply_window_icon(root: Any, path: Path, default: bool) -> None:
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


def install_window_icon(root: Any, *, default: bool = False) -> None:
    """Keep TG Proxy's icon after CTk's delayed Windows titlebar setup."""
    if sys.platform != "win32":
        return
    path = app_icon_path()
    if not path.is_file():
        log.warning("Application icon is missing: %s", path)
        return

    _icon_windows[root] = default
    _apply_window_icon(root, path, default)
    # CTkToplevel unconditionally installs its own icon after 200 ms.
    # Apply ours afterwards for every window, not only the hidden app root.
    from ui.branding import current_icon
    initial = current_icon()
    pending = root.after(300, lambda: _apply_window_icon(
        root, path if initial == current_icon() else app_icon_path(), default))

    def cancel_pending(event):
        if event.widget is root:
            _icon_windows.pop(root, None)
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

    bg: tuple = ("#EDF2F4", "#0D1117")
    surface: tuple = ("#FFFFFF", "#171E27")
    surface_alt: tuple = ("#F2F6F8", "#1D2732")
    sidebar_bg: tuple = ("#F8FBFC", "#121921")
    field_bg: tuple = ("#F6F9FB", "#10161D")
    field_border: tuple = ("#71828E", "#647988")
    field_hover: tuple = ("#E0EBF0", "#2B3D4B")
    secondary_hover: tuple = ("#E5EDF2", "#293743")
    code_bg: tuple = ("#F8FAFC", "#0F151D")
    glass_edge: tuple = ("#D4DFE4", "#2C3945")
    glass_glow: tuple = ("#E5F6F1", "#142D2D")

    # Accent ink sits on cards. Filled controls have their own shade so a
    # saturated button and a luminous chart trace can both remain readable.
    accent: tuple = ("#006A54", "#59F4AD")
    accent_fill: tuple = ("#006A54", "#59F4AD")
    accent_hover: tuple = ("#004E40", "#86FFCC")
    accent_soft: tuple = ("#D1F3E6", "#164237")
    selected_hover: tuple = ("#BDEBD9", "#205041")
    on_accent: tuple = ("#FFFFFF", "#022D20")
    on_accent_disabled: tuple = ("#BCE3DC", "#175844")
    text_primary: tuple = ("#142333", "#F3F7FC")
    text_secondary: tuple = ("#374C60", "#C7D3DE")
    text_muted: tuple = ("#475D70", "#AEBFCC")

    success: tuple = ("#006647", "#78FFC0")
    warning: tuple = ("#815007", "#FFD48A")
    warning_bg: tuple = ("#FFF1D8", "#403326")
    danger: tuple = ("#A12240", "#FFB0A3")

    ui_font_family: str = "Sans"
    mono_font_family: str = "Monospace"

    design: str = "emerald"
    upload_accent: tuple = ("#00628A", "#6AEFFC")
    download_fill: tuple = ("#0CC899", "#59F4AD")
    upload_fill: tuple = ("#16AAE4", "#6AEFFC")
    ambient_color: tuple = ("#12B6A1", "#129DA5")
    ambient_wing: tuple = ("#48D8BC", "#D5FFF4")
    switch_progress: tuple = ("#3FCAA9", "#59F4AD")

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


_THEMES = {
    "emerald": CtkTheme(),
    "sapphire": CtkTheme(
        design="sapphire",
        bg=("#EDF1F8", "#0D111B"),
        surface=("#FFFFFF", "#171F2E"),
        surface_alt=("#F1F5FC", "#1E2A3D"),
        sidebar_bg=("#F8FAFF", "#111A29"),
        field_bg=("#F6F8FD", "#101825"),
        glass_edge=("#D2DEED", "#2B3A51"),
        glass_glow=("#E7F1FF", "#182D49"),
        accent=("#084AB7", "#68CAFF"),
        accent_fill=("#104FD6", "#104CD3"),
        accent_hover=("#003CA8", "#1259EC"),
        accent_soft=("#D0E3FF", "#153F79"),
        selected_hover=("#C5DCFF", "#1A477D"),
        on_accent=("#FFFFFF", "#FFFFFF"),
        on_accent_disabled=("#EAF0FF", "#DDEAFF"),
        text_primary=("#0C2043", "#F5F8FF"),
        text_secondary=("#253D67", "#D4E3FF"),
        text_muted=("#3E557A", "#B6CDF4"),
        success=("#124AB0", "#78D8FF"),
        upload_accent=("#5538A8", "#C0A2FF"),
        download_fill=("#388EFF", "#1671FF"),
        upload_fill=("#936BFF", "#7754FF"),
        ambient_color=("#1268ED", "#1766FF"),
        ambient_wing=("#6CBFFF", "#DAF1FF"),
        switch_progress=("#62ACFF", "#68CAFF"),
    ),
    "pearl": CtkTheme(
        design="pearl",
        bg=("#F1EFF7", "#110F19"),
        surface=("#FFFFFF", "#201D2B"),
        surface_alt=("#F6F4FC", "#2A2538"),
        sidebar_bg=("#FBF9FE", "#191622"),
        field_bg=("#F9F7FD", "#151320"),
        glass_edge=("#E0DBED", "#3B344F"),
        glass_glow=("#F1EBFF", "#302445"),
        accent=("#5B25B6", "#D1ABFF"),
        accent_fill=("#692CD0", "#D1ABFF"),
        accent_hover=("#461396", "#E0C8FF"),
        accent_soft=("#E1D2FF", "#452B73"),
        selected_hover=("#DAC8FF", "#513783"),
        on_accent=("#FFFFFF", "#261040"),
        on_accent_disabled=("#EDE1FF", "#492C70"),
        text_primary=("#210F35", "#FBF7FF"),
        text_secondary=("#3E275A", "#E9DEFF"),
        text_muted=("#59426E", "#CEBBED"),
        success=("#5723AE", "#D1B4FF"),
        upload_accent=("#8323A2", "#EB9EFF"),
        download_fill=("#8650FF", "#9551FF"),
        upload_fill=("#C663FF", "#D267FF"),
        ambient_color=("#9455ED", "#9057FA"),
        ambient_wing=("#C0A3FF", "#F3E2FF"),
        switch_progress=("#B38AFF", "#D1ABFF"),
    ),
    "amber": CtkTheme(
        design="amber",
        bg=("#F5F1EE", "#151315"),
        surface=("#FFFFFF", "#231F21"),
        surface_alt=("#FBF6F1", "#2D2829"),
        sidebar_bg=("#FFFBF8", "#1C191C"),
        field_bg=("#FBF8F5", "#191618"),
        glass_edge=("#E5DBD1", "#453836"),
        glass_glow=("#FFF0E1", "#37271F"),
        accent=("#933900", "#FF9C47"),
        accent_fill=("#A63D00", "#FF8A28"),
        accent_hover=("#782A00", "#FFB870"),
        accent_soft=("#FFDCBC", "#572E15"),
        selected_hover=("#FFD0AC", "#623419"),
        on_accent=("#FFFFFF", "#2A1004"),
        on_accent_disabled=("#FFE2C9", "#562503"),
        text_primary=("#301A12", "#FFF4E8"),
        text_secondary=("#523122", "#FFE3CC"),
        text_muted=("#6D493A", "#DDBFAA"),
        success=("#873200", "#FFA04C"),
        upload_accent=("#944030", "#FFC0A0"),
        download_fill=("#F57310", "#FF6F05"),
        upload_fill=("#E68661", "#F49D77"),
        ambient_color=("#EA7011", "#FF660A"),
        ambient_wing=("#FFB36C", "#FFE8CD"),
        switch_progress=("#FF9751", "#FF9C47"),
    ),
}


def ctk_theme_for_platform(design: str | None = None) -> CtkTheme:
    """Resolve an explicit preview or the active palette using native fonts."""
    theme = _THEMES[current_design() if design is None else normalize_design(design)]
    if sys.platform == "win32":
        return replace(theme, ui_font_family="Segoe UI", mono_font_family="Consolas")
    if sys.platform == "darwin":
        return replace(theme, ui_font_family="Helvetica Neue", mono_font_family="Menlo")
    return theme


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
            "corner_radius": 12, "fg_color": theme.accent_fill,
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
            "corner_radius": 6, "border_width": 2, "fg_color": theme.accent_fill,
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
            "fg_color": theme.field_hover, "progress_color": theme.accent,
            "border_color": theme.field_border,
        },
        "CTkSlider": {
            "fg_color": theme.field_hover, "progress_color": theme.accent,
            "button_color": theme.accent, "button_hover_color": theme.accent_hover,
        },
        "CTkOptionMenu": {
            "corner_radius": 10, "fg_color": theme.surface_alt,
            "button_color": theme.surface_alt, "button_hover_color": theme.field_hover,
            "text_color": theme.text_primary, "text_color_disabled": theme.text_muted,
        },
        "CTkComboBox": {
            "corner_radius": 10, "border_width": 1, "fg_color": theme.field_bg,
            "border_color": theme.field_border, "button_color": theme.surface_alt,
            "button_hover_color": theme.field_hover, "text_color": theme.text_primary,
            "text_color_disabled": theme.text_muted,
        },
        "CTkScrollbar": {
            "button_color": theme.field_border, "button_hover_color": theme.text_muted,
        },
        "CTkSegmentedButton": {
            "corner_radius": 14, "border_width": 4, "fg_color": theme.field_bg,
            "selected_color": theme.accent_soft, "selected_hover_color": theme.selected_hover,
            "unselected_color": theme.field_bg,
            "unselected_hover_color": theme.secondary_hover,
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
    tint: Optional[tuple] = None, radius: int = 18, ambient: bool = False, **options: Any,
) -> Any:
    """Make an appearance-aware, framed surface on any desktop Tk backend."""
    return glass(ctk.CTkFrame, ambient=ambient, design=theme.design)(
        parent, fg_color=theme.surface if tint is None else tint, corner_radius=radius,
        border_width=1, border_color=theme.glass_edge, **options,
    )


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
                button._keyboard_focus = focused
                button.configure(
                    border_color=focus_color if focused else normal_border,
                    border_width=max(1, normal_width) if focused else normal_width,
                )
        except tkinter.TclError:
            pass  # A queued focus change can outlive the button's native widgets.

    # CTk's binding surface is its canvas. Tk focus traversal needs its Frame.
    tkinter.Frame.configure(button, takefocus=button.register(can_focus))
    cancel_ctk_timers_on_destroy(button)
    for sequence in ("<Return>", "<space>"):
        tkinter.Misc.bind(button, sequence, activate, add="+")
    # Tk may deliver a pending focus change without an Event during window teardown.
    tkinter.Misc.bind(button, "<FocusIn>", lambda _event=None: focus_changed(True), add="+")
    tkinter.Misc.bind(button, "<FocusOut>", lambda _event=None: focus_changed(False), add="+")


def cancel_ctk_timers_on_destroy(widget: Any) -> None:
    """Cancel only this widget's pending Tk callbacks before Tcl forgets them.

    CTk schedules timers for button clicks, textbox scrollbars and titlebars.
    Tkinter removes their Python commands on destroy but leaves Tcl's timers
    queued, so closing one window can raise errors in the next window.
    """
    def cancel(event: Any) -> None:
        if event.widget is not widget:
            return
        commands = set(getattr(widget, "_tclCommands", None) or ())
        tk = widget.tk
        for timer in tk.splitlist(tk.call("after", "info")):
            script, _ = tk.splitlist(tk.call("after", "info", timer))
            if script in commands:
                widget.after_cancel(timer)

    # CTkTextbox.bind delegates to its inner Text, which owns no such timers.
    tkinter.Misc.bind(widget, "<Destroy>", cancel, add="+")
