from __future__ import annotations

from typing import Any, Callable, Tuple
from tkinter import Misc, TclError

from proxy import get_link_host
from ui.ctk_controls import create_entry, create_label
from ui.ctk_theme import (
    FIRST_RUN_FRAME_PAD, CtkTheme, enable_ctk_button_keyboard, fit_ctk_label,
    main_content_frame,
)
from ui.ctk_tooltip import attach_ctk_tooltip
from ui.icons import icon_image
from ui.i18n import t
from ui.settings_form import (
    TrayConfigFormWidgets as TrayConfigFormWidgets,
    install_tray_config_form as install_tray_config_form,
    validate_config_form as validate_config_form,
)


def tray_settings_scroll_and_footer(
    ctk: Any,
    content_parent: Any,
    theme: CtkTheme,
) -> Tuple[Any, Any]:
    content = ctk.CTkFrame(content_parent, fg_color="transparent")
    footer = ctk.CTkFrame(content_parent, fg_color="transparent")
    footer.pack(side="bottom", fill="x")
    content.pack(fill="both", expand=True)
    return content, footer


def install_tray_config_buttons(
    ctk: Any,
    frame: Any,
    theme: CtkTheme,
    *,
    on_save: Callable[[], None],
    on_cancel: Callable[[], None],
    busy_var: Any = None,
) -> None:
    panel = ctk.CTkFrame(
        frame, fg_color=theme.surface, corner_radius=16,
        border_width=1, border_color=theme.field_border,
    )
    panel.pack(fill="x", pady=(10, 0))
    btn_frame = ctk.CTkFrame(panel, fg_color="transparent")
    btn_frame.pack(fill="x", padx=12, pady=10)
    hint_frame = ctk.CTkFrame(btn_frame, fg_color="transparent")
    hint_frame.pack(side="left", fill="x", expand=True, padx=(0, 12))
    hint = create_label(
        ctk, hint_frame, theme, t("settings.save_hint"), size=11,
        wraplength=220, justify="left",
    )
    hint.pack(fill="x")
    fit_ctk_label(hint, hint_frame)
    save_btn = ctk.CTkButton(
        btn_frame, text=t("button.save"), width=126, height=42,
        image=icon_image("check", theme, 16, color="accent_text"), compound="left",
        font=(theme.ui_font_family, 13, "bold"), corner_radius=11,
        fg_color=theme.accent, hover_color=theme.accent_hover,
        text_color=theme.accent_text, border_width=1, border_color=theme.accent,
        command=on_save)
    save_btn.pack(side="right", padx=(10, 0))
    attach_ctk_tooltip(save_btn, t("tip.save"))
    cancel_btn = ctk.CTkButton(
        btn_frame, text=t("button.cancel"), width=100, height=42,
        font=(theme.ui_font_family, 13), corner_radius=11,
        fg_color=theme.field_bg, hover_color=theme.field_border,
        text_color=theme.text_primary, border_width=1,
        border_color=theme.field_border,
        command=on_cancel)
    cancel_btn.pack(side="right")
    attach_ctk_tooltip(cancel_btn, t("tip.cancel"))
    enable_ctk_button_keyboard(save_btn, focus_color=theme.text_primary)
    enable_ctk_button_keyboard(cancel_btn, focus_color=theme.accent)
    if busy_var is not None:
        def sync_busy(*_):
            state = "disabled" if busy_var.get() else "normal"
            save_btn.configure(state=state)
            cancel_btn.configure(state=state)

        busy_trace = busy_var.trace_add("write", sync_busy)
        sync_busy()

        def release_busy_trace(event):
            if event.widget is frame:
                try:
                    busy_var.trace_remove("write", busy_trace)
                except TclError:
                    pass

        Misc.bind(frame, "<Destroy>", release_busy_trace, add="+")


def populate_first_run_window(
    ctk: Any,
    root: Any,
    theme: CtkTheme,
    *,
    host: str,
    port: int,
    secret: str,
    on_done: Callable[[bool], None],
) -> None:
    link_host = get_link_host(host)
    fpx, fpy = FIRST_RUN_FRAME_PAD
    frame = main_content_frame(ctk, root, theme, padx=fpx, pady=fpy)
    content = ctk.CTkScrollableFrame(
        frame, fg_color="transparent", corner_radius=0,
        scrollbar_button_color=theme.field_border,
        scrollbar_button_hover_color=theme.text_secondary,
    )
    footer = ctk.CTkFrame(
        frame, fg_color=theme.surface, corner_radius=16,
        border_width=1, border_color=theme.field_border,
    )
    footer.pack(side="bottom", fill="x", pady=(10, 0))
    content.pack(fill="both", expand=True)

    hero = ctk.CTkFrame(
        content, fg_color=theme.surface, corner_radius=20,
        border_width=1, border_color=theme.field_border,
    )
    hero.pack(fill="x", pady=(0, 12))
    brand = ctk.CTkFrame(hero, fg_color="transparent")
    brand.pack(fill="x", padx=16, pady=(14, 8))
    icon_tile = ctk.CTkFrame(brand, fg_color=theme.accent_soft, corner_radius=13)
    icon_tile.pack(side="left", padx=(0, 10))
    ctk.CTkLabel(
        icon_tile, text="", image=icon_image("logo", theme, 28, color="accent"), width=44, height=44,
    ).pack()
    create_label(ctk, brand, theme, "TG Proxy", size=15, bold=True,
                 secondary=False).pack(side="left")
    heading = create_label(
        ctk, hero, theme, t("first_run.heading"), size=24,
        bold=True, secondary=False, justify="left",
    )
    heading.pack(fill="x", padx=16)
    subtitle = create_label(
        ctk, hero, theme, t("first_run.subtitle"), size=13,
        wraplength=420, justify="left",
    )
    subtitle.pack(fill="x", padx=16, pady=(4, 14))
    fit_ctk_label(heading, hero, inset=32)
    fit_ctk_label(subtitle, hero, inset=32)
    connection = ctk.CTkFrame(
        content, fg_color=theme.surface_alt, corner_radius=16,
        border_width=1, border_color=theme.field_border,
    )
    connection.pack(fill="x", pady=(0, 12))
    ctk.CTkLabel(
        connection, text="", image=icon_image("network", theme, 22, color="accent"),
        width=32,
    ).pack(side="left", padx=(14, 10), pady=12)
    address = ctk.CTkFrame(connection, fg_color="transparent")
    address.pack(side="left", fill="x", expand=True, padx=(0, 14), pady=12)
    create_label(ctk, address, theme, t("first_run.local_proxy"), size=11).pack(anchor="w")
    local_proxy = ctk.CTkLabel(
        address, text=f"{link_host}:{port}", anchor="w", justify="left",
        font=(theme.mono_font_family, 16, "bold"), text_color=theme.text_primary,
    )
    local_proxy.pack(fill="x")
    fit_ctk_label(local_proxy, address)
    tray_hint = create_label(
        ctk, content, theme, t("first_run.tray_hint"), size=12,
        wraplength=450, justify="left",
    )
    tray_hint.pack(fill="x", padx=3, pady=(0, 12))
    fit_ctk_label(tray_hint, content, inset=6)
    manual = ctk.CTkFrame(
        content, fg_color=theme.surface, corner_radius=16,
        border_width=1, border_color=theme.field_border,
    )
    manual_fields = ctk.CTkFrame(manual, fg_color="transparent")
    manual_fields.pack(fill="x", padx=12, pady=12)
    manual_hint = create_label(
        ctk, manual_fields, theme, t("first_run.manual_hint"), size=12,
        wraplength=450, justify="left",
    )
    manual_hint.pack(fill="x", pady=(0, 6))
    fit_ctk_label(manual_hint, manual_fields)
    for key, value in (("label.host", link_host), ("label.port", port),
                       ("label.secret", "dd" + secret)):
        create_label(ctk, manual_fields, theme, t(key), size=11).pack(anchor="w", pady=(8, 5))
        variable = ctk.StringVar(master=root, value=str(value))
        create_entry(ctk, manual_fields, theme, var=variable, state="readonly").pack(fill="x")

    expanded = False

    def toggle_manual():
        nonlocal expanded
        expanded = not expanded
        if expanded:
            manual.pack(fill="x", pady=(8, 0))
        else:
            manual.pack_forget()
        manual_button.configure(image=icon_image("arrow-down" if expanded else "arrow-right", theme, 16, color="accent"))

    manual_button = ctk.CTkButton(
        content, text=t("first_run.manual_toggle"), height=40, anchor="w",
        image=icon_image("arrow-right", theme, 16, color="accent"), compound="left",
        fg_color=theme.field_bg, hover_color=theme.surface_alt,
        border_width=1, border_color=theme.field_border, corner_radius=11,
        text_color=theme.text_primary, font=(theme.ui_font_family, 12), command=toggle_manual,
    )
    manual_button.pack(fill="x")
    enable_ctk_button_keyboard(manual_button, focus_color=theme.accent)
    connect_button = ctk.CTkButton(
        footer, text=t("first_run.connect"), height=44, corner_radius=11,
        image=icon_image("arrow-right", theme, 18, color="accent_text"), compound="right",
        font=(theme.ui_font_family, 14, "bold"), fg_color=theme.accent,
        hover_color=theme.accent_hover, text_color=theme.accent_text,
        border_width=1, border_color=theme.accent,
        command=lambda: on_done(True),
    )
    connect_button.pack(fill="x", padx=10, pady=(10, 0))
    later_button = ctk.CTkButton(
        footer, text=t("first_run.later"), height=36, corner_radius=11,
        font=(theme.ui_font_family, 12), fg_color=theme.surface,
        border_width=1, border_color=theme.field_border,
        hover_color=theme.field_bg, text_color=theme.text_secondary,
        command=lambda: on_done(False),
    )
    later_button.pack(fill="x", padx=10, pady=(8, 10))
    enable_ctk_button_keyboard(connect_button, focus_color=theme.text_primary)
    enable_ctk_button_keyboard(later_button, focus_color=theme.accent)
    root.protocol("WM_DELETE_WINDOW", lambda: on_done(False))
