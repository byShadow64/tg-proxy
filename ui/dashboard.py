from __future__ import annotations

import time
from functools import lru_cache
from typing import Callable

from PIL import Image, ImageDraw

from proxy import __version__
from proxy.stats import stats
from ui.glass import glass
from ui.ctk_theme import (
    CtkTheme, apply_ctk_appearance, ctk_theme_for_platform, enable_ctk_button_keyboard, glass_panel,
)
from ui.appearance_dialog import AppearanceDialog
from ui.design import set_design
from ui.i18n import get_language, t
from ui.icons import icon_image
from ui import branding
from ui.log_viewer import LogViewer
from ui.traffic_chart import TrafficChart, TrafficHistory
from ui.update_button import SidebarUpdates
from ui.background_task import BackgroundTask
from ui.connection_diagnostics import ConnectionDiagnostics
from ui.window_placement import place_toplevel
from utils.live_logs import live_logs
from utils.helper_config import effective_helper_mode
from utils.connection_diagnostics import make_snapshot


OVERVIEW_MAX_WIDTH = 1000


def _traffic_value(value):
    russian = get_language() == "ru"
    units = ("Б", "КБ", "МБ", "ГБ", "ТБ") if russian else ("B", "KB", "MB", "GB", "TB")
    for unit in units:
        if value < 1024 or unit == units[-1]:
            number = f"{value:.1f}".removesuffix(".0")
            return f"{number.replace('.', ',') if russian else number} {unit}"
        value /= 1024


@lru_cache(maxsize=2)
def _ambient_image(color, accent, wing):
    """A static route and folded wing in the sidebar's flexible space."""
    falloff = Image.radial_gradient("L").resize((504, 510)).point(
        lambda edge: round(58 * (1 - edge / 255) ** 2))
    layer = Image.new("RGBA", falloff.size, color)
    layer.putalpha(falloff)
    draw = ImageDraw.Draw(layer)
    for path in (
        [(24, 240), (120, 183), (312, 297), (462, 207)],
        [(84, 150), (240, 240), (414, 135)],
        [(48, 402), (204, 312), (318, 378), (444, 303)],
        [(120, 183), (218, 126), (366, 207)],
    ):
        draw.line(path, fill=accent + "26", width=3)
        for x, y in path[1:-1]:
            draw.ellipse((x - 6, y - 6, x + 6, y + 6), fill=accent + "50")
    draw.line([(45, 332), (132, 281), (195, 317), (269, 274)], fill=accent + "A0", width=5)
    for x, y in ((132, 281), (195, 317)):
        draw.ellipse((x - 9, y - 9, x + 9, y + 9), fill=accent)
    tip = (378, 126)
    draw.polygon([(163, 195), tip, (230, 219)], fill=wing)
    draw.polygon([(230, 219), tip, (249, 235), (237, 284)], fill=color)
    draw.polygon([(237, 284), (249, 235), (283, 255)], fill=accent)
    draw.polygon([(249, 235), tip, (325, 283)], fill=accent + "CC")
    return layer


class DashboardView:
    def __init__(self, ctk, root, theme: CtkTheme, config: dict, *,
                 running, on_telegram, on_settings, on_restart,
                 config_path, on_close, log_source=live_logs, on_copy=None, on_update=None,
                 on_stop=None, get_diagnostics_snapshot=None, on_routes=None,
                 get_connection_config=None, listener_ready=None,
                 persist_appearance=None, on_icon_change=None):
        self.ctk, self.root, self.theme = ctk, root, theme
        self.config, self.running = config, running
        self.listener_ready = listener_ready
        self.get_connection_config = get_connection_config or (lambda: self.config)
        self._on_telegram, self._on_restart = on_telegram, on_restart
        self._on_stop = on_stop
        self._on_settings, self._on_update, self._on_copy = on_settings, on_update, on_copy
        self._on_routes = on_routes or on_settings
        self._get_snapshot = get_diagnostics_snapshot or (lambda: make_snapshot(self.config, running=self.running()))
        self._persist_appearance, self._on_icon_change = persist_appearance, on_icon_change
        self.appearance_dialog = None
        self.updates = self.connection_diagnostics = None
        self._stopping = False
        self._proxy_controls_state = None
        self.stop_task = BackgroundTask(root)
        self.config_path, self.on_close = config_path, on_close
        self.closed = self.logs_visible = False
        self._last_stats_update = 0.0
        self._refresh_id = None
        self._language = get_language()
        self.history = TrafficHistory()
        root.title(t("dashboard.title"))
        root.configure(fg_color=theme.bg)
        root.attributes("-topmost", False)
        root.grid_rowconfigure(0, weight=1)
        root.grid_columnconfigure(1, weight=1)

        main_area = ctk.CTkFrame(root, fg_color="transparent", corner_radius=0)
        main_area.grid(row=0, column=1, sticky="nsew", padx=(16, 14), pady=14)
        main_area.grid_columnconfigure(0, weight=1)
        main_area.grid_rowconfigure(0, weight=1)
        main = self._main_column = ctk.CTkFrame(
            main_area, width=OVERVIEW_MAX_WIDTH, fg_color="transparent", corner_radius=0,
        )
        # A centered, non-stretched grid cell takes up to the requested width.
        main.grid(row=0, column=0, sticky="ns")
        main.grid_propagate(False)
        main.grid_columnconfigure(0, weight=1)
        main.grid_rowconfigure(1, weight=1)
        body = self._body = ctk.CTkFrame(main, fg_color="transparent", corner_radius=0)
        body.grid(row=1, column=0, sticky="nsew")
        body.grid_rowconfigure(0, weight=1)
        body.grid_columnconfigure(0, weight=1)
        self.overview = ctk.CTkScrollableFrame(
            body, fg_color="transparent", corner_radius=0,
            scrollbar_button_color=(theme.field_border[0], theme.glass_edge[1]),
            scrollbar_button_hover_color=theme.text_muted,
        )
        self.overview.grid(row=0, column=0, sticky="nsew")
        self.overview.grid_columnconfigure(0, weight=1)
        # A remapped canvas may keep its old <Configure> state. Refit its
        # embedded window when returning from Logs, even at the same width.
        self.overview._parent_canvas.bind("<Map>", self.overview._fit_frame_dimensions_to_canvas, add="+")

        self._build_widgets()
        self._log_source = log_source
        self.log_viewer = None
        root.protocol("WM_DELETE_WINDOW", self.close)
        # Set the initial size after all scrollable children exist. CTk can
        # pump geometry events while constructing widgets; sizing first can
        # leave the overview's embedded window at the old canvas width.
        place_toplevel(root, 1080, 760, minimum=(860, 640))
        self._page_labels()
        self.refresh()

    def _build_widgets(self):
        ctk, root, theme, main = self.ctk, self.root, self.theme, self._main_column
        self._translated_widgets = []
        sidebar = self._sidebar = self._surface(root, color=theme.sidebar_bg, width=190)
        sidebar.grid(row=0, column=0, sticky="nsew", padx=(14, 0), pady=14)
        sidebar.grid_propagate(False)
        sidebar.grid_columnconfigure(0, weight=1)
        sidebar.grid_rowconfigure(4, weight=1)
        brand = ctk.CTkFrame(sidebar, fg_color="transparent")
        brand.grid(row=0, column=0, sticky="ew", padx=17, pady=(22, 24))
        ctk.CTkLabel(brand, text="", image=branding.brand_image(44), width=44, height=44).pack(
            side="left", padx=(0, 10))
        ctk.CTkLabel(brand, text="TG Proxy", font=(theme.ui_font_family, 18, "bold"),
                     text_color=theme.text_primary).pack(side="left")
        navigation = glass_panel(ctk, sidebar, theme, tint=theme.field_bg, radius=16)
        navigation.grid(row=1, column=0, sticky="ew", padx=12)
        self.overview_button = self._nav(navigation, "dashboard.overview", "overview", self.show_overview)
        self.logs_button = self._nav(navigation, "logs.title", "activity", self.show_logs)
        ctk.CTkFrame(sidebar, height=1, fg_color=theme.glass_edge, corner_radius=0).grid(
            row=2, column=0, sticky="ew", padx=23, pady=13)
        preferences = ctk.CTkFrame(sidebar, fg_color="transparent")
        preferences.grid(row=3, column=0, sticky="ew", padx=12)
        self.settings_button = self._nav(preferences, "settings.title", "settings", self._on_settings)
        if self._persist_appearance is not None:
            self.appearance_button = self._nav(preferences, "appearance.title", "palette", self.show_appearance)
        sidebar_wash = ctk.CTkFrame(sidebar, width=1, height=1, fg_color="transparent")
        sidebar_wash.grid(row=4, column=0, sticky="nsew", padx=8)
        ctk.CTkLabel(sidebar_wash, text="", image=ctk.CTkImage(
            light_image=_ambient_image(theme.ambient_color[0], theme.accent[0], theme.ambient_wing[0]),
            dark_image=_ambient_image(theme.ambient_color[1], theme.accent[1], theme.ambient_wing[1]),
            size=(168, 170),
        )).place(relx=0.5, rely=0.5, anchor="center")
        sidebar_footer = glass_panel(ctk, sidebar, theme, tint=theme.surface_alt, radius=15)
        sidebar_footer.grid(row=5, column=0, sticky="ew", padx=10, pady=(8, 11))
        if self.updates is None:
            self.updates = SidebarUpdates(ctk, sidebar_footer, theme, on_update=self._on_update)
        else:
            self.updates.build_widgets(ctk, sidebar_footer, theme)
        self.updates.frame.pack(fill="x", padx=12, pady=(11, 6))
        ctk.CTkLabel(sidebar_footer, text=f"v{__version__}", anchor="w",
                     font=(theme.mono_font_family, 11), text_color=theme.text_muted).pack(
            fill="x", padx=12, pady=(0, 7))

        header = self._header = self._surface(main, ambient=True)
        header.grid(row=0, column=0, sticky="ew", pady=(0, 13))
        header.grid_columnconfigure(0, weight=1)
        self.page_title = ctk.CTkLabel(
            header, text="", anchor="w", font=(theme.ui_font_family, 26, "bold"),
            text_color=theme.text_primary,
        )
        self.page_title.grid(row=0, column=0, sticky="w", padx=18, pady=(10, 11))
        self.status = glass(ctk.CTkLabel)(
            header, text="", corner_radius=16, padx=12, height=34, compound="left",
            font=(theme.ui_font_family, 12, "bold"),
        )
        self.status.grid(row=0, column=1, sticky="e", padx=(8, 15))
        hero = self._surface(self.overview, color=theme.glass_glow, ambient=True)
        hero.grid(row=0, column=0, sticky="ew", pady=(0, 13))
        hero.grid_columnconfigure(0, weight=1)
        intro = ctk.CTkFrame(hero, fg_color="transparent")
        intro.grid(row=0, column=0, sticky="w", padx=20, pady=(17, 16))
        intro_label = ctk.CTkFrame(intro, fg_color="transparent")
        intro_label.pack(anchor="w")
        ctk.CTkLabel(intro_label, text="", height=21, width=15,
                     image=icon_image("connection", theme, 15, color="accent")).pack(side="left", padx=(0, 5))
        self._localized(ctk.CTkLabel(
            intro_label, height=21, anchor="w",
            font=(theme.ui_font_family, 11, "bold"), text_color=theme.accent,
        ), "dashboard.local_channel").pack(side="left")
        self.connection_title = ctk.CTkLabel(
            intro, text="", height=36, anchor="w", font=(theme.ui_font_family, 25, "bold"),
            text_color=theme.text_primary,
        )
        self.connection_title.pack(anchor="w", pady=(4, 1))
        connections = ctk.CTkFrame(intro, fg_color="transparent")
        connections.pack(anchor="w")
        self.metrics, self.metric_details = {}, {}
        self.metrics["connections"] = ctk.CTkLabel(
            connections, text="0", height=22, fg_color=theme.accent_soft, corner_radius=6, padx=7,
            font=(theme.mono_font_family, 12, "bold"), text_color=theme.accent,
        )
        self.metrics["connections"].pack(side="left", padx=(0, 7))
        self._localized(ctk.CTkLabel(
            connections, height=22, font=(theme.ui_font_family, 12), text_color=theme.text_secondary,
        ), "dashboard.connections").pack(side="left")
        self.metric_details["connections"] = ctk.CTkLabel(
            connections, height=22, font=(theme.ui_font_family, 11), text_color=theme.text_muted,
        )
        self.metric_details["connections"].pack(side="left", padx=(10, 0))
        connection_actions = ctk.CTkFrame(intro, fg_color="transparent")
        connection_actions.pack(anchor="w", pady=(13, 0))
        self.telegram_button = self._localized(glass(ctk.CTkButton, primary=True)(
            connection_actions, height=42, corner_radius=13, font=(theme.ui_font_family, 13, "bold"),
            border_spacing=7,
            fg_color=theme.accent_fill, hover_color=theme.accent_hover, text_color=theme.on_accent,
            text_color_disabled=theme.on_accent_disabled,
            image=icon_image("arrow-right", theme, 16, color="on_accent"),
            compound="right", command=self._on_telegram,
        ), "dashboard.connect_telegram")
        self.telegram_button.pack(side="left")
        enable_ctk_button_keyboard(self.telegram_button, focus_color=theme.text_primary)
        self.stop_button = glass(ctk.CTkButton)(
            connection_actions, text=t("dashboard.stop_proxy"), height=42, width=154,
            corner_radius=13, font=(theme.ui_font_family, 12, "bold"),
            fg_color=theme.surface, hover_color=theme.surface_alt,
            border_width=1, border_color=theme.glass_edge,
            text_color=theme.danger, text_color_disabled=theme.text_muted,
            image=icon_image("stop", theme, 15, color="danger"), command=self.stop_proxy,
        )
        self.stop_button.pack(side="left", padx=(10, 0))
        enable_ctk_button_keyboard(self.stop_button, focus_color=theme.accent)

        endpoint = glass_panel(ctk, hero, theme, tint=theme.field_bg, radius=16, width=178)
        endpoint.grid(row=0, column=1, sticky="nsew", padx=(0, 12), pady=12)
        endpoint.grid_columnconfigure(0, weight=1)
        ctk.CTkLabel(
            endpoint, text="", image=icon_image("server", theme, 20, color="accent"),
            width=34, height=34, fg_color=theme.glass_glow, corner_radius=11,
        ).grid(row=0, column=0, sticky="w", padx=16, pady=(12, 4))
        self.endpoint = ctk.CTkLabel(
            endpoint, text="", width=1, wraplength=145, justify="left", anchor="w",
            font=(theme.mono_font_family, 15, "bold"),
            text_color=theme.text_primary,
        )
        self.endpoint.grid(row=1, column=0, sticky="ew", padx=16)
        self.endpoint_port = ctk.CTkLabel(
            endpoint, text="", anchor="w", font=(theme.mono_font_family, 12),
            text_color=theme.text_secondary,
        )
        self.endpoint_port.grid(row=2, column=0, sticky="w", padx=16, pady=(0, 8))
        self.copy_button = self._localized(glass(ctk.CTkButton)(
            endpoint, width=135, height=30, corner_radius=10,
            fg_color=theme.surface_alt, hover_color=(theme.field_hover[0], theme.glass_edge[1]),
            text_color=theme.text_primary,
            anchor="w", image=icon_image("copy", theme, 14), font=(theme.ui_font_family, 11),
            command=self._on_copy or self._copy_link,
        ), "dashboard.copy_link")
        enable_ctk_button_keyboard(self.copy_button, focus_color=theme.accent)
        self.copy_button.grid(row=3, column=0, sticky="ew", padx=10, pady=(0, 10))

        def fit_actions(_event):
            # Use the actual viewport. The buttons themselves affect the
            # requested size of the intro, especially during the first layout.
            width = self.telegram_button.winfo_reqwidth() + self.stop_button.winfo_reqwidth()
            padding = round((20 * 2 + 12 + 10) * intro._get_widget_scaling())
            required = width + endpoint.winfo_reqwidth() + padding
            narrow = self.overview._parent_canvas.winfo_width() < required
            side = "top" if narrow else "left"
            if self.stop_button.pack_info()["side"] != side:
                self.telegram_button.pack(side=side, anchor="w")
                self.stop_button.pack(side=side, anchor="w", padx=0 if narrow else (10, 0),
                                      pady=(8, 0) if narrow else 0)

        self._fit_binding = self.overview._parent_canvas.bind("<Configure>", fit_actions, add="+")
        connection_actions.bind("<Configure>", fit_actions, add="+")
        endpoint.bind("<Configure>", fit_actions, add="+")

        traffic = self._surface(self.overview)
        traffic.grid(row=1, column=0, sticky="ew", pady=(0, 13))
        traffic_header = ctk.CTkFrame(traffic, fg_color="transparent")
        traffic_header.pack(fill="x", padx=17, pady=(14, 8))
        ctk.CTkLabel(
            traffic_header, text="", height=22, width=18, image=icon_image("activity", theme, 18, color="accent"),
        ).pack(side="left", padx=(0, 6))
        self._localized(ctk.CTkLabel(
            traffic_header, height=22,
            font=(theme.ui_font_family, 16, "bold"), text_color=theme.text_primary,
        ), "dashboard.network_speed").pack(side="left")
        self._localized(ctk.CTkLabel(
            traffic_header, height=22, font=(theme.ui_font_family, 12), text_color=theme.text_muted,
        ), "dashboard.last_minute").pack(side="right")
        speed_panels = ctk.CTkFrame(traffic, fg_color="transparent")
        speed_panels.pack(fill="x", padx=13, pady=(0, 13))
        speed_panels.grid_columnconfigure((0, 1), weight=1, uniform="speed")
        self.speed_rates, self.speed_totals, self.charts = {}, {}, {}
        for column, (key, caption, arrow, color, surface, series) in enumerate((
            ("down", "dashboard.download_speed", "arrow-down", theme.accent, theme.glass_glow, 2),
            ("up", "dashboard.upload_speed", "arrow-up", theme.upload_accent, theme.surface_alt, 1),
        )):
            panel = glass_panel(ctk, speed_panels, theme, tint=surface, radius=16, width=1)
            panel.grid(row=0, column=column, sticky="nsew", padx=(0, 5) if column == 0 else (5, 0))
            panel_title = ctk.CTkFrame(panel, fg_color="transparent")
            panel_title.pack(fill="x", padx=14, pady=(10, 0))
            ctk.CTkLabel(panel_title, text="", height=20, width=15,
                         image=icon_image(arrow, theme, 15, color=color)).pack(side="left", padx=(0, 5))
            self._localized(ctk.CTkLabel(
                panel_title, height=20,
                font=(theme.ui_font_family, 12, "bold"), text_color=color, anchor="w",
            ), caption).pack(side="left")
            self.speed_rates[key] = ctk.CTkLabel(
                panel, text="", height=36, font=(theme.ui_font_family, 26, "bold"),
                text_color=theme.text_primary, anchor="w",
            )
            self.speed_rates[key].pack(fill="x", padx=14)
            self.speed_totals[key] = ctk.CTkLabel(
                panel, text="", height=18, font=(theme.ui_font_family, 12),
                text_color=theme.text_secondary, anchor="w",
            )
            self.speed_totals[key].pack(fill="x", padx=14)
            self.charts[key] = TrafficChart(
                ctk, panel, theme, self.history, series=series, accent=color, background=surface,
            )
            self.charts[key].frame.pack(fill="x", padx=9, pady=(3, 6))

        if self.connection_diagnostics is None:
            self.connection_diagnostics = ConnectionDiagnostics(
                ctk, self.overview, theme, get_snapshot=self._get_snapshot,
                running=self.running, on_restart=self._on_restart,
                on_routes=self._on_routes, on_telegram=self._on_telegram,
            )
        else:
            self.connection_diagnostics.build_widgets(ctk, self.overview, theme)
        self.connection_diagnostics.frame.configure(corner_radius=20, border_color=theme.glass_edge)
        self.connection_diagnostics.frame.grid(row=2, column=0, sticky="ew", pady=(0, 13))

        routing = glass_panel(ctk, self.overview, theme, radius=16)
        routing.grid(row=3, column=0, sticky="ew", pady=(0, 4))
        routing.grid_columnconfigure(0, weight=1)
        self.routes = ctk.CTkLabel(
            routing, text="", width=1, anchor="w", justify="left", wraplength=500,
            font=(theme.ui_font_family, 12), text_color=theme.text_secondary,
        )
        self.routes.grid(row=0, column=0, sticky="ew", padx=(14, 0), pady=(9, 0))
        self.restart_button = self._localized(glass(ctk.CTkButton)(
            routing, width=140, height=30, corner_radius=8,
            fg_color=theme.surface_alt, hover_color=(theme.field_hover[0], theme.glass_edge[1]),
            text_color=theme.text_primary,
            image=icon_image("restart", theme, 15), font=(theme.ui_font_family, 11), command=self._on_restart,
        ), "dashboard.restart")
        enable_ctk_button_keyboard(self.restart_button, focus_color=theme.accent)
        self.restart_button.grid(row=0, column=1, padx=(10, 10), pady=(9, 0))
        self.diagnostics = ctk.CTkLabel(
            routing, text="", width=1, anchor="w", justify="left", wraplength=630,
            font=(theme.ui_font_family, 11), text_color=theme.text_muted,
        )
        self.diagnostics.grid(row=1, column=0, columnspan=2, sticky="ew", padx=14, pady=(6, 12))
        routing.bind("<Configure>", self._fit_footer, add="+")

    def show_appearance(self):
        if self.appearance_dialog is None or not self.appearance_dialog.window.winfo_exists():
            self.appearance_dialog = AppearanceDialog(
                self.ctk, self.root, self.theme, self.config,
                persist=self._persist_appearance, on_saved=self._apply_appearance,
            )
        self.appearance_dialog.present()

    def _apply_appearance(self, changed):
        if "app_icon" in changed:
            branding.set_app_icon(self.config["app_icon"])
            if self._on_icon_change is not None:
                self._on_icon_change()
        if "appearance" in changed:
            # Keep an already-open, unsaved Settings editor in sync.
            for window in self.root._root().winfo_children():
                if isinstance(window, self.ctk.CTkToplevel):
                    window.event_generate("<<AppearanceSaved>>")
        if "design" not in changed:
            return
        set_design(self.config["design"])
        apply_ctk_appearance(self.ctk, self.config.get("appearance", "auto"))
        self.theme = theme = ctk_theme_for_platform()
        # Keep the native window, scroll viewport, traffic history and running
        # background tasks. Only the controls holding the old colors are rebuilt.
        self.root.after_cancel(self._refresh_id)
        self._refresh_id = None
        self.connection_diagnostics.release_widgets()
        self._sidebar.destroy()
        self._header.destroy()
        viewport = self.overview._parent_canvas
        viewport.unbind("<Configure>", self._fit_binding)
        for child in self.overview.winfo_children():
            child.destroy()
        self.root.configure(fg_color=theme.bg)
        self.overview.configure(
            fg_color=theme.bg, scrollbar_button_color=(theme.field_border[0], theme.glass_edge[1]),
            scrollbar_button_hover_color=theme.text_muted,
        )
        self._build_widgets()
        if self.log_viewer is not None:
            old = self.log_viewer
            self.log_viewer = self._create_log_viewer()
            self.log_viewer.set_filter(level=old.level_menu.get(), query=old.search_var.get())
            selection = old.text.tag_ranges("sel")
            if selection:
                self.log_viewer.text.tag_add("sel", *selection)
            self.log_viewer.text.yview_moveto(old.text.yview()[0])
            old.frame.destroy()
            if self.logs_visible:
                self.show_logs()
        self._proxy_controls_state = None
        self._last_stats_update = 0.0
        self._page_labels()
        self.refresh()

    def _surface(self, parent, *, color=None, **options):
        return glass_panel(self.ctk, parent, self.theme, tint=color, radius=20, **options)

    def _localized(self, widget, key):
        self._translated_widgets.append((widget, key))
        widget.configure(text=t(key))
        return widget

    def _nav(self, parent, key, icon, callback):
        button = self._localized(glass(self.ctk.CTkButton)(
            parent, height=41, corner_radius=13, anchor="w", border_spacing=12,
            image=icon_image(icon, self.theme, 19), font=(self.theme.ui_font_family, 13),
            fg_color="transparent", hover_color=self.theme.secondary_hover,
            text_color=self.theme.text_secondary, command=callback,
        ), key)
        enable_ctk_button_keyboard(button, focus_color=self.theme.accent)
        button.pack(fill="x", padx=7, pady=5)
        return button

    def _page_labels(self):
        self.page_title.configure(text=t("logs.title" if self.logs_visible else "dashboard.overview"))
        for button, active in ((self.overview_button, not self.logs_visible), (self.logs_button, self.logs_visible)):
            button.configure(fg_color=self.theme.accent_soft if active else "transparent",
                             hover_color=(self.theme.selected_hover[0], self.theme.surface_alt[1])
                             if active else self.theme.secondary_hover,
                             text_color=self.theme.text_primary if active else self.theme.text_secondary)

    def _fit_footer(self, event):
        width = max(200, int(event.width / self.routes._get_widget_scaling()))
        self.routes.configure(wraplength=max(160, width - 178))
        self.diagnostics.configure(wraplength=max(160, width - 28))

    def _copy_link(self):
        from proxy.utils import get_link_host
        cfg = self.get_connection_config()
        host = get_link_host(cfg.get("host", "127.0.0.1"))
        port, secret = cfg.get("port", 1443), cfg.get("secret", "")
        self.root.clipboard_clear()
        self.root.clipboard_append(f"tg://proxy?server={host}&port={port}&secret=dd{secret}")

    def _refresh_language(self):
        language = get_language()
        if language == self._language:
            return
        self._language = language
        self.root.title(t("dashboard.title"))
        for widget, key in self._translated_widgets:
            widget.configure(text=t(key))
        self._page_labels()
        self.updates.refresh()
        if self.log_viewer is not None:
            self.log_viewer.refresh_language()
        self._last_stats_update = 0.0

    def _create_log_viewer(self):
        return LogViewer(
            self.ctk, self._body, self.theme, self._log_source, self.show_overview,
            show_back=False, show_header=False,
        )

    def show_logs(self):
        if self.log_viewer is None:
            self.log_viewer = self._create_log_viewer()
        self.overview.grid_remove()
        self._main_column.grid(sticky="nsew")
        self.log_viewer.frame.grid(row=0, column=0, sticky="nsew")
        self.logs_visible = True
        self._page_labels()
        self.log_viewer.refresh()

    def show_overview(self):
        if self.log_viewer is not None:
            self.log_viewer.frame.grid_remove()
        self._main_column.grid(sticky="ns")
        self.overview.grid()
        self.logs_visible = False
        self._page_labels()

    def stop_proxy(self):
        if self.closed or self._stopping or self._on_stop is None or not self.running():
            return
        self._stopping = True
        self._update_proxy_controls()

        def finish():
            self._stopping = False
            self._last_stats_update = 0.0
            self.refresh()

        self.stop_task.start(self._on_stop, lambda result: None, finish)

    def _update_proxy_controls(self):
        alive = self.running()
        ready = alive and not self._stopping and (self.listener_ready is None or self.listener_ready())
        # A live worker owns the port lifecycle even while it cannot accept clients.
        transition = ("dashboard.stopping" if self._stopping else
                      "dashboard.listener_pending" if alive and not ready else None)
        response = stats.last_response if ready else None
        state = (alive, ready, self._stopping, get_language())
        if state != self._proxy_controls_state or response != getattr(self, "_last_response", None):
            self._last_response = response
            title = t(transition or ("dashboard.ready" if ready else "dashboard.offline"))
            if response:
                stamp, route = response
                title = t("dashboard.last_response", at=time.strftime("%H:%M:%S", time.localtime(stamp)))
                if route:
                    title += " · " + route
            self.connection_title.configure(text=title, font=(self.theme.ui_font_family, 17 if response else 23, "bold"))
        if state == self._proxy_controls_state:
            return
        self._proxy_controls_state = state
        status_color = "warning" if transition else "accent" if ready else "text_secondary"
        self.status.configure(
            text=t(transition or ("dashboard.running" if ready else "dashboard.stopped")),
            image=icon_image("activity" if transition else "check" if ready else "stop",
                             self.theme, 13, color=status_color),
            fg_color=self.theme.warning_bg if transition else
            self.theme.accent_soft if ready else self.theme.surface_alt,
            text_color=getattr(self.theme, status_color),
        )
        self.telegram_button.configure(
            text=t("dashboard.connect_telegram" if alive else "dashboard.start_proxy"),
            command=self._on_telegram if alive else self._on_restart,
            image=icon_image("arrow-right" if alive else "restart", self.theme, 16, color="on_accent"),
            state="disabled" if transition else "normal",
        )
        self.stop_button.configure(
            text=t("dashboard.stopping" if self._stopping else "dashboard.stop_proxy"),
            state="normal" if alive and self._on_stop is not None and not self._stopping else "disabled",
        )
        self.restart_button.configure(state="disabled" if transition else "normal")

    def refresh(self):
        if self.closed:
            return
        if self._refresh_id is not None:
            self.root.after_cancel(self._refresh_id)
            self._refresh_id = None
        self._refresh_language()
        self.updates.refresh()
        self.connection_diagnostics.refresh()
        self._update_proxy_controls()
        now = time.monotonic()
        if now - self._last_stats_update >= 1:
            self._last_stats_update = now
            cfg = self.get_connection_config()
            self.endpoint.configure(text=str(cfg.get("host", "127.0.0.1")))
            self.endpoint_port.configure(text=t("dashboard.port", port=cfg.get("port", 1443)))
            self.metrics["connections"].configure(text=str(stats.connections_active))
            self.metric_details["connections"].configure(text=t(
                "dashboard.total_connections", count=f"{stats.connections_total:,}".replace(",", " ")))
            uploaded, downloaded = stats.bytes_up, stats.bytes_down
            up, down = self.history.sample(uploaded, downloaded, now)
            for key, rate, total in (("down", down, downloaded), ("up", up, uploaded)):
                self.speed_rates[key].configure(text=t("dashboard.speed_value", value=_traffic_value(rate)))
                self.speed_totals[key].configure(text=t("dashboard.traffic_total", value=_traffic_value(total)))
                self.charts[key].refresh()
            self.routes.configure(text=t(
                "dashboard.route_counts", helper=stats.connections_helper,
                websocket=stats.connections_ws, cloudflare=stats.connections_cfproxy,
                tcp=stats.connections_tcp_fallback,
            ))
            mode = effective_helper_mode(cfg)
            if mode == "tls-pin" and cfg.get("helper_auto") is True:
                mode = "auto"
            self.diagnostics.configure(text=t(
                "dashboard.route_mode", mode=t(f"helper.mode.{mode}")) + "\n" + t(
                    "dashboard.config_location", path=self.config_path))
        if self.logs_visible:
            self.log_viewer.refresh()
        self._refresh_id = self.root.after(250, self.refresh)

    def close(self):
        if self.closed:
            return
        self.closed = True
        if self.appearance_dialog is not None and self.appearance_dialog.window.winfo_exists():
            self.appearance_dialog.cancel()
        self.connection_diagnostics.close()
        if self._refresh_id is not None:
            self.root.after_cancel(self._refresh_id)
        try:
            self.root.destroy()
        finally:
            self.on_close()


def build_dashboard(ctk, root, theme: CtkTheme, config: dict, *,
                    running: Callable[[], bool], on_telegram: Callable[[], None],
                    on_settings: Callable[[], None],
                    on_restart: Callable[[], None], config_path: str,
                    on_close: Callable[[], None], log_source=live_logs,
                    on_copy: Callable[[], None] = None,
                    on_update: Callable[[], None] = None,
                    on_stop: Callable[[], None] = None,
                    get_diagnostics_snapshot: Callable = None,
                    on_routes: Callable[[], None] = None,
                    get_connection_config: Callable = None,
                    listener_ready: Callable[[], bool] = None,
                    persist_appearance: Callable[[dict], None] = None,
                    on_icon_change: Callable[[], None] = None) -> DashboardView:
    return DashboardView(
        ctk, root, theme, config, running=running, on_telegram=on_telegram,
        on_settings=on_settings, on_restart=on_restart,
        config_path=config_path, on_close=on_close, log_source=log_source,
        on_copy=on_copy, on_update=on_update, on_stop=on_stop,
        get_diagnostics_snapshot=get_diagnostics_snapshot, on_routes=on_routes,
        get_connection_config=get_connection_config, listener_ready=listener_ready,
        persist_appearance=persist_appearance, on_icon_change=on_icon_change,
    )
