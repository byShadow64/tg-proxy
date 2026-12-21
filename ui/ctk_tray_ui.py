from __future__ import annotations

from typing import Any, Callable, Tuple
from tkinter import Misc, TclError

from proxy import get_link_host
from ui.ctk_controls import create_action_button, create_entry, create_label
from ui.ctk_theme import (
    FIRST_RUN_FRAME_PAD, CtkTheme, fit_ctk_label, glass_panel,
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
) -> Tuple[Any, Any]:
    btn_frame = ctk.CTkFrame(frame, fg_color="transparent")
    btn_frame.pack(fill="x", padx=2, pady=(14, 0))
    hint_frame = ctk.CTkFrame(btn_frame, fg_color="transparent")
    hint_frame.pack(side="left", fill="x", expand=True, padx=(0, 12))
    hint = create_label(
        ctk, hint_frame, theme, t("settings.save_hint"), size=13,
        wraplength=220, justify="left",
    )
    hint.pack(fill="x")
    fit_ctk_label(hint, hint_frame)
    save_btn = create_action_button(
        ctk, btn_frame, theme, primary=True, text=t("button.save"), width=126,
        image=icon_image("check", theme, 16, color="accent_text"), compound="left",
        command=on_save)
    save_btn.pack(side="right", padx=(10, 0))
    attach_ctk_tooltip(save_btn, t("tip.save"))
    cancel_btn = create_action_button(
        ctk, btn_frame, theme, text=t("button.cancel"), width=100,
        command=on_cancel)
    cancel_btn.pack(side="right")
    attach_ctk_tooltip(cancel_btn, t("tip.cancel"))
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
    return save_btn, cancel_btn


def populate_first_run_window(
    ctk: Any,
    root: Any,
    theme: CtkTheme,
    *,
    host: str,
    port: int,
    secret: str,
    on_done: Callable[[bool], None],
    listener_ready: Callable[[], bool] | None = None,
    running: Callable[[], bool] | None = None,
) -> None:
    link_host = get_link_host(host)
    fpx, fpy = FIRST_RUN_FRAME_PAD
    frame = main_content_frame(ctk, root, theme, padx=fpx, pady=fpy)
    content = ctk.CTkScrollableFrame(
        frame, fg_color="transparent", corner_radius=0,
        scrollbar_button_color=theme.field_border,
        scrollbar_button_hover_color=theme.text_secondary,
    )
    footer = glass_panel(ctk, frame, theme)
    footer.pack(side="bottom", fill="x", pady=(10, 0))
    content.pack(fill="both", expand=True)

    hero = glass_panel(ctk, content, theme, tint=theme.glass_glow, radius=21)
    hero.pack(fill="x", pady=(0, 12))
    brand = ctk.CTkFrame(hero, fg_color="transparent")
    brand.pack(fill="x", padx=16, pady=(10, 8))
    ctk.CTkLabel(
        brand, text="", image=icon_image("logo", theme, 48, color="accent"), width=48, height=48,
    ).pack(side="left", padx=(0, 12))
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
    connection = glass_panel(ctk, content, theme, tint=theme.surface_alt)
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
    manual = glass_panel(ctk, content, theme)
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

    manual_button = create_action_button(
        ctk, content, theme, text=t("first_run.manual_toggle"), height=40, anchor="w",
        image=icon_image("arrow-right", theme, 16, color="accent"), compound="left",
        font=(theme.ui_font_family, 12), command=toggle_manual,
    )
    manual_button.pack(fill="x")
    connect_button = create_action_button(
        ctk, footer, theme, primary=True, text=t("first_run.connect"), height=44,
        image=icon_image("arrow-right", theme, 18, color="accent_text"), compound="right",
        font=(theme.ui_font_family, 14, "bold"),
        command=lambda: on_done(True) if listener_ready is None or listener_ready() else None,
    )
    connect_button.pack(fill="x", padx=10, pady=(10, 0))
    later_button = create_action_button(
        ctk, footer, theme, text=t("first_run.later"), height=38,
        font=(theme.ui_font_family, 12), fg_color=theme.surface,
        text_color=theme.text_secondary,
        command=lambda: on_done(False),
    )
    later_button.pack(fill="x", padx=10, pady=(8, 10))
    root.protocol("WM_DELETE_WINDOW", lambda: on_done(False))
    if listener_ready is not None:
        status = pending = None

        def refresh():
            nonlocal status, pending
            ready = listener_ready()
            state = "ready" if ready else "starting" if running is not None and running() else "stopped"
            if status != state:
                status = state
                heading.configure(text=t("first_run.heading" if ready else
                                         "dashboard.listener_pending" if state == "starting" else "dashboard.offline"))
                subtitle.configure(text=t("first_run.subtitle" if ready else "first_run.wait"))
                connect_button.configure(state="normal" if ready else "disabled")
            pending = root.after(250, refresh)

        def cancel(event):
            if event.widget is root and pending is not None:
                root.after_cancel(pending)

        root.bind("<Destroy>", cancel, add="+")
        refresh()
