from __future__ import annotations

import sys
import time
from functools import lru_cache
from typing import Callable

from PIL import Image, ImageDraw

from proxy import __version__
from proxy.stats import stats
from ui.glass import glass
from ui.ctk_theme import (
    CtkTheme, apply_ctk_appearance, cancel_ctk_timers_on_destroy, ctk_theme_for_platform,
    enable_ctk_button_keyboard, glass_panel,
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


@lru_cache(maxsize=8)
def _flight_image(color, accent, wing):
    """Folded paper and a single dotted route. No Tk objects in this cache."""
    glow = Image.radial_gradient("L").resize((780, 420)).point(
        lambda value: round(72 * (1 - value / 255) ** 2))
    image = Image.new("RGBA", glow.size, color)
    image.putalpha(glow)
    draw = ImageDraw.Draw(image)
    for offset, alpha in ((0, "20"), (54, "2D"), (108, "38")):
        draw.arc((190 + offset, 6 + offset // 2, 654 - offset, 412 - offset // 2),
                 10, 350, fill=accent + alpha, width=3)
    for x, y in ((336, 22), (581, 282), (650, 168), (240, 341)):
        draw.ellipse((x - 6, y - 6, x + 6, y + 6), fill=accent + "BC")
    for start in range(0, 60, 2):
        points = []
        for n in (start, start + 1):
            t = n / 60
            points.append((30 + 340 * t, 312 + 42 * t - 90 * t * t))
        draw.line(points, fill=accent + "A0", width=4)
    tip = (568, 67)
    draw.polygon([(260, 183), tip, (358, 214)], fill=wing)
    draw.polygon([(358, 214), tip, (388, 232), (374, 306)], fill=color)
    draw.polygon([(374, 306), (388, 232), (438, 264)], fill=accent)
    draw.polygon([(388, 232), tip, (503, 318)], fill=accent + "E3")
    return image


class DashboardView:
    def __init__(self, ctk, root, theme: CtkTheme, config: dict, *,
                 running, on_telegram, on_settings, on_restart,
                 config_path, on_close, log_source=live_logs, on_copy=None, on_update=None,
                 on_stop=None, get_diagnostics_snapshot=None, on_routes=None,
                 get_connection_config=None, listener_ready=None, restart_pending=None,
                 persist_appearance=None, on_icon_change=None):
        self.ctk, self.root, self.theme = ctk, root, theme
        self.config, self.running = config, running
        self.listener_ready = listener_ready
        self.restart_pending = restart_pending or (lambda: False)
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
        cancel_ctk_timers_on_destroy(root)
        root.title(t("dashboard.title"))
        root.configure(fg_color=theme.bg)
        root.attributes("-topmost", False)
        root.grid_rowconfigure(0, weight=1)
        root.grid_columnconfigure(1, weight=1)

        main_area = ctk.CTkFrame(root, fg_color="transparent", corner_radius=0)
        main_area.grid(row=0, column=1, sticky="nsew", padx=(24, 10), pady=18)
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
            scrollbar_button_color=theme.bg, scrollbar_button_hover_color=theme.bg,
        )
        self.overview.grid(row=0, column=0, sticky="nsew")
        self.overview.grid_columnconfigure(0, weight=1)
        self._scrollable = None
        self.overview._parent_canvas.configure(yscrollcommand=self._scroll_range)
        # A remapped canvas may keep its old <Configure> state. Refit its
        # embedded window when returning from Logs, even at the same width.
        self.overview._parent_canvas.bind("<Map>", self.overview._fit_frame_dimensions_to_canvas, add="+")

        self._build_widgets()
        self._log_source = log_source
        self.log_viewer = None
        find = "<Command-KeyPress-f>" if sys.platform == "darwin" else "<Control-KeyPress-f>"
        root.bind(find, self._find_in_log, add="+")
        root.protocol("WM_DELETE_WINDOW", self.close)
        # Set the initial size after all scrollable children exist. CTk can
        # pump geometry events while constructing widgets; sizing first can
        # leave the overview's embedded window at the old canvas width.
        place_toplevel(root, 1080, 760, minimum=(860, 640))
        self._page_labels()
        self.refresh()

    def _scroll_range(self, first, last):
        # Reserve the gutter to keep text from reflowing whenever results open.
        bar = self.overview._scrollbar
        bar.set(first, last)
        # CTk's scrollbar redraw processes idle geometry callbacks. Use its
        # final range, which may have changed during that nested pass.
        visible = bar.get() != (0.0, 1.0)
        if self._scrollable != visible:
            self._scrollable = visible
            theme = self.theme
            bar.configure(
                button_color=theme.field_border if visible else theme.bg,
                button_hover_color=theme.text_muted if visible else theme.bg,
            )

    def _build_widgets(self):
        self._translated_widgets = []
        self._build_sidebar()
        self._build_header()
        self._build_connection()
        self._build_traffic()
        if self.connection_diagnostics is None:
            self.connection_diagnostics = ConnectionDiagnostics(
                self.ctk, self.overview, self.theme, get_snapshot=self._get_snapshot,
                running=self.running, on_restart=self._on_restart,
                on_routes=self._on_routes, on_telegram=self._on_telegram,
            )
        else:
            self.connection_diagnostics.build_widgets(self.ctk, self.overview, self.theme)
        self.connection_diagnostics.frame.grid(row=2, column=0, sticky="ew", pady=(0, 14))
        self._build_routes()

    def _build_sidebar(self):
        ctk, theme = self.ctk, self.theme
        sidebar = self._sidebar = ctk.CTkFrame(self.root, fg_color=theme.sidebar_bg, width=212, corner_radius=0)
        sidebar.grid(row=0, column=0, sticky="nsew")
        sidebar.grid_propagate(False)
        sidebar.grid_columnconfigure(0, weight=1)
        sidebar.grid_rowconfigure(4, weight=1)
        ctk.CTkFrame(sidebar, width=1, corner_radius=0, bg_color=theme.glass_edge, fg_color="transparent").grid(
            row=0, rowspan=7, column=1, sticky="ns")
        brand = ctk.CTkFrame(sidebar, fg_color="transparent")
        brand.grid(row=0, column=0, sticky="ew", padx=20, pady=(22, 26))
        ctk.CTkLabel(brand, text="", image=branding.brand_image(44), width=44, height=44).grid(
            row=0, column=0, rowspan=2, padx=(0, 12))
        ctk.CTkLabel(brand, text="TG Proxy", font=(theme.ui_font_family, 18, "bold"),
                     height=24, text_color=theme.text_primary).grid(row=0, column=1, sticky="w")
        ctk.CTkLabel(brand, text=f"v{__version__}", height=18, text_color=theme.text_muted,
                     font=(theme.mono_font_family, 12)).grid(row=1, column=1, sticky="w")

        navigation = ctk.CTkFrame(sidebar, fg_color="transparent")
        navigation.grid(row=1, column=0, sticky="ew", padx=13)
        self.overview_button = self._nav(navigation, "dashboard.overview", "overview", self.show_overview)
        self.logs_button = self._nav(navigation, "logs.title", "logs", self.show_logs)
        ctk.CTkFrame(sidebar, height=1, bg_color=theme.glass_edge, fg_color="transparent", corner_radius=0).grid(
            row=2, column=0, sticky="ew", padx=23, pady=14)
        preferences = ctk.CTkFrame(sidebar, fg_color="transparent")
        preferences.grid(row=3, column=0, sticky="ew", padx=13)
        self.settings_button = self._nav(preferences, "settings.title", "settings", self._on_settings)
        if self._persist_appearance is not None:
            self.appearance_button = self._nav(preferences, "appearance.title", "palette", self.show_appearance)
        ctk.CTkFrame(sidebar, height=1, bg_color=theme.glass_edge, fg_color="transparent", corner_radius=0).grid(
            row=5, column=0, sticky="ew", padx=23, pady=14)
        if self.updates is None:
            self.updates = SidebarUpdates(ctk, sidebar, theme, on_update=self._on_update, width=179)
        else:
            self.updates.build_widgets(ctk, sidebar, theme)
        self.updates.frame.grid(row=6, column=0, sticky="ew", padx=16, pady=(0, 22))

    def _build_header(self):
        ctk, theme = self.ctk, self.theme
        header = self._header = ctk.CTkFrame(self._main_column, fg_color="transparent")
        header.grid(row=0, column=0, sticky="ew", pady=(0, 14))
        header.grid_columnconfigure(0, weight=1)
        self.page_title = ctk.CTkLabel(
            header, text="", anchor="w", font=(theme.ui_font_family, 28, "bold"),
            text_color=theme.text_primary,
        )
        self.page_title.grid(row=0, column=0, sticky="w", padx=3, pady=3)
        self.status = ctk.CTkLabel(
            header, text="", corner_radius=16, padx=10, height=32, compound="left",
            font=(theme.ui_font_family, 13, "bold"),
        )
        self.status.grid(row=0, column=1, sticky="e", padx=(8, 17))

    def _build_connection(self):
        ctk, theme = self.ctk, self.theme
        hero = self._surface(self.overview, color=theme.glass_glow)
        hero.grid(row=0, column=0, sticky="ew", pady=(0, 14))
        hero.grid_columnconfigure(1, weight=1)
        intro = ctk.CTkFrame(hero, fg_color="transparent")
        intro.grid(row=0, column=0, sticky="w", padx=(22, 10), pady=(16, 18))
        self.connection_title = ctk.CTkLabel(
            intro, text="", height=36, anchor="w", justify="left", wraplength=420,
            font=(theme.ui_font_family, 24, "bold"), text_color=theme.text_primary,
        )
        self.connection_title.pack(anchor="w")
        connections = ctk.CTkFrame(intro, fg_color="transparent")
        connections.pack(anchor="w", pady=(3, 0))
        self.metrics, self.metric_details = {}, {}
        self._localized(ctk.CTkLabel(
            connections, height=22, font=(theme.ui_font_family, 13), text_color=theme.text_secondary,
        ), "dashboard.connections").pack(side="left")
        self.metrics["connections"] = ctk.CTkLabel(
            connections, text="0", height=22, font=(theme.ui_font_family, 14, "bold"), text_color=theme.accent,
        )
        self.metrics["connections"].pack(side="left", padx=(6, 12))
        ctk.CTkFrame(connections, width=1, height=14, corner_radius=0, bg_color=theme.field_border,
                     fg_color="transparent").pack(
            side="left", padx=(0, 12))
        self.metric_details["connections"] = ctk.CTkLabel(
            connections, height=22, font=(theme.ui_font_family, 13), text_color=theme.text_secondary,
        )
        self.metric_details["connections"].pack(side="left")
        connection_actions = ctk.CTkFrame(intro, fg_color="transparent")
        connection_actions.pack(anchor="w", pady=(15, 0))
        self.telegram_button = self._localized(glass(ctk.CTkButton, primary=True)(
            connection_actions, height=44, width=192, corner_radius=12,
            font=(theme.ui_font_family, 14, "bold"), border_spacing=8,
            fg_color=theme.accent_fill, hover_color=theme.accent_hover, text_color=theme.on_accent,
            text_color_disabled=theme.on_accent_disabled, compound="right", command=self._on_telegram,
        ), "dashboard.connect_telegram")
        self.telegram_button.pack(side="left")
        enable_ctk_button_keyboard(self.telegram_button, focus_color=theme.text_primary)
        self.stop_button = glass(ctk.CTkButton)(
            connection_actions, text=t("dashboard.stop_proxy"), height=44, width=134,
            corner_radius=12, font=(theme.ui_font_family, 13, "bold"),
            fg_color=theme.surface, hover_color=theme.surface_alt,
            border_width=1, border_color=theme.glass_edge,
            text_color=theme.text_primary, text_color_disabled=theme.text_muted,
            image=icon_image("stop", theme, 18, color="danger"), command=self.stop_proxy,
        )
        self.stop_button.pack(side="left", padx=(10, 0))
        enable_ctk_button_keyboard(self.stop_button, focus_color=theme.accent)

        # The artwork lives in the remaining width, never pushing controls
        # out of the viewport when the address or localized caption grows.
        space = ctk.CTkFrame(hero, width=1, height=1, fg_color="transparent", corner_radius=0)
        space.grid(row=0, column=1, sticky="nsew", padx=(0, 18), pady=8)
        plane = ctk.CTkLabel(space, text="", width=1, height=1, image=ctk.CTkImage(
            light_image=_flight_image(theme.ambient_color[0], theme.accent[0], theme.ambient_wing[0]),
            dark_image=_flight_image(theme.ambient_color[1], theme.accent[1], theme.ambient_wing[1]),
            size=(234, 126),
        ))
        plane.place(relx=.5, rely=.5, anchor="center")

        def fit_actions(event):
            scale = intro._get_widget_scaling()
            required = self.telegram_button.winfo_reqwidth() + self.stop_button.winfo_reqwidth() + 60 * scale
            side = "top" if event.width < required else "left"
            if self.stop_button.pack_info()["side"] != side:
                self.telegram_button.pack(side=side, anchor="w")
                self.stop_button.pack(side=side, anchor="w", padx=0 if side == "top" else (10, 0),
                                      pady=(8, 0) if side == "top" else 0)

        self._fit_binding = self.overview._parent_canvas.bind("<Configure>", fit_actions, add="+")
        ctk.CTkFrame(hero, height=1, bg_color=theme.glass_edge, fg_color="transparent", corner_radius=0).grid(
            row=1, column=0, columnspan=2, sticky="ew", padx=22)
        endpoint = ctk.CTkFrame(hero, fg_color="transparent")
        endpoint.grid(row=2, column=0, columnspan=2, sticky="ew", padx=(22, 17), pady=10)
        endpoint.grid_columnconfigure(3, weight=1)
        ctk.CTkLabel(endpoint, text="", width=18, image=icon_image("server", theme, 18)).grid(
            row=0, column=0, padx=(0, 7))
        endpoint_label = self._localized(ctk.CTkLabel(
            endpoint, anchor="w",
            font=(theme.ui_font_family, 13), text_color=theme.text_secondary,
        ), "dashboard.local_channel")
        endpoint_label.grid(row=0, column=1, padx=(0, 14))
        self.endpoint = ctk.CTkLabel(
            endpoint, text="", width=1, wraplength=165, justify="left", anchor="w",
            font=(theme.mono_font_family, 14, "bold"), text_color=theme.text_primary,
        )
        self.endpoint.grid(row=0, column=2, sticky="w")
        self.endpoint_port = ctk.CTkLabel(
            endpoint, text="", anchor="w", font=(theme.ui_font_family, 13), text_color=theme.text_secondary,
        )
        self.endpoint_port.grid(row=0, column=3, sticky="w", padx=(14, 4))
        self.copy_button = self._localized(glass(ctk.CTkButton)(
            endpoint, width=144, height=34, corner_radius=10, border_spacing=5,
            fg_color="transparent", hover_color=theme.selected_hover,
            text_color=theme.accent, image=icon_image("copy", theme, 16, color="accent"),
            font=(theme.ui_font_family, 13, "bold"), command=self._on_copy or self._copy_link,
        ), "dashboard.copy_link")
        enable_ctk_button_keyboard(self.copy_button, focus_color=theme.accent)
        self.copy_button.grid(row=0, column=4, sticky="e")

        def fit_address(_event):
            # Only the address may wrap. Keep a five-digit port and the
            # localized copy action intact even with an expanded IPv6 host.
            scale = endpoint._get_widget_scaling()
            occupied = sum(w.winfo_reqwidth() for w in (endpoint_label, self.endpoint_port, self.copy_button))
            available = int((endpoint.winfo_width() - occupied) / scale) - 66
            wrap = max(80, min(390, available))
            if self.endpoint.cget("wraplength") != wrap:
                self.endpoint.configure(wraplength=wrap)

        for widget in (endpoint, endpoint_label, self.endpoint_port, self.copy_button):
            widget.bind("<Configure>", fit_address, add="+")

    def _build_traffic(self):
        ctk, theme = self.ctk, self.theme
        traffic = ctk.CTkFrame(self.overview, fg_color="transparent")
        traffic.grid(row=1, column=0, sticky="ew", pady=(1, 14))
        traffic.grid_columnconfigure((0, 1), weight=1, uniform="speed")
        self._localized(ctk.CTkLabel(
            traffic, height=28, font=(theme.ui_font_family, 17, "bold"), text_color=theme.text_primary,
        ), "dashboard.network_speed").grid(row=0, column=0, sticky="w", padx=3, pady=(0, 10))
        self._localized(ctk.CTkLabel(
            traffic, height=28, font=(theme.ui_font_family, 13), text_color=theme.text_muted,
        ), "dashboard.last_minute").grid(row=0, column=1, sticky="e", padx=3, pady=(0, 10))
        self.speed_rates, self.speed_totals, self.charts = {}, {}, {}
        for column, (key, caption, arrow, color, series) in enumerate((
            ("down", "dashboard.download_speed", "arrow-down", theme.accent, 2),
            ("up", "dashboard.upload_speed", "arrow-up", theme.upload_accent, 1),
        )):
            panel = self._surface(traffic, width=1)
            panel.grid(row=1, column=column, sticky="nsew", padx=(0, 7) if column == 0 else (7, 0))
            panel_title = ctk.CTkFrame(panel, fg_color="transparent")
            panel_title.pack(fill="x", padx=18, pady=(13, 1))
            ctk.CTkLabel(panel_title, height=22, width=18, text="", image=icon_image(
                arrow, theme, 18, color=color)).pack(side="left", padx=(0, 5))
            self._localized(ctk.CTkLabel(
                panel_title, height=22,
                font=(theme.ui_font_family, 14, "bold"), text_color=color,
            ), caption).pack(side="left")
            self.speed_totals[key] = ctk.CTkLabel(
                panel_title, text="", height=22, font=(theme.ui_font_family, 13), text_color=theme.text_muted,
            )
            self.speed_totals[key].pack(side="right")
            self.speed_rates[key] = ctk.CTkLabel(
                panel, text="", height=38, font=(theme.ui_font_family, 26, "bold"),
                text_color=theme.text_primary, anchor="w",
            )
            self.speed_rates[key].pack(fill="x", padx=18)
            self.charts[key] = TrafficChart(
                ctk, panel, theme, self.history, series=series, accent=color, background=theme.surface,
            )
            self.charts[key].frame.pack(fill="x", padx=17, pady=(3, 10))

    def _build_routes(self):
        ctk, theme = self.ctk, self.theme
        routing = self._surface(self.overview)
        routing.grid(row=3, column=0, sticky="ew", pady=(0, 4))
        routing.grid_columnconfigure(0, weight=1)
        self.routes = ctk.CTkLabel(
            routing, text="", width=1, height=22, anchor="w", justify="left", wraplength=500,
            font=(theme.ui_font_family, 13, "bold"), text_color=theme.text_primary,
        )
        self.routes.grid(row=0, column=0, sticky="ew", padx=(20, 0), pady=(14, 0))
        self.restart_button = self._localized(glass(ctk.CTkButton)(
            routing, width=146, height=36, corner_radius=10,
            fg_color=theme.surface_alt, hover_color=theme.field_hover, text_color=theme.text_primary,
            image=icon_image("restart", theme, 16), font=(theme.ui_font_family, 13), command=self._on_restart,
        ), "dashboard.restart")
        enable_ctk_button_keyboard(self.restart_button, focus_color=theme.accent)
        self.restart_button.grid(row=0, column=1, rowspan=2, padx=(12, 18), pady=12)
        self.diagnostics = ctk.CTkLabel(
            routing, text="", width=1, anchor="w", justify="left", wraplength=630,
            font=(theme.ui_font_family, 12), text_color=theme.text_muted,
        )
        self.diagnostics.grid(row=1, column=0, sticky="ew", padx=(20, 0), pady=(4, 14))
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
        self._scrollable = None
        self.overview.configure(fg_color=theme.bg)
        self._scroll_range(*viewport.yview())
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
            parent, height=44, corner_radius=12, anchor="w", border_spacing=14,
            image=icon_image(icon, self.theme, 19), font=(self.theme.ui_font_family, 14),
            fg_color="transparent", hover_color=self.theme.secondary_hover,
            text_color=self.theme.text_secondary, command=callback,
        ), key)
        enable_ctk_button_keyboard(button, focus_color=self.theme.accent)
        button.pack(fill="x", pady=3)
        return button

    def _page_labels(self):
        self.page_title.configure(text=t("logs.title" if self.logs_visible else "dashboard.overview"))
        for button, icon, active in ((self.overview_button, "overview", not self.logs_visible),
                                     (self.logs_button, "logs", self.logs_visible)):
            button.configure(fg_color=self.theme.accent_soft if active else "transparent",
                             hover_color=self.theme.selected_hover if active else self.theme.secondary_hover,
                             image=icon_image(icon, self.theme, 19, color="accent" if active else "text_secondary"),
                             font=(self.theme.ui_font_family, 14, "bold" if active else "normal"),
                             text_color=self.theme.accent if active else self.theme.text_secondary)

    def _fit_footer(self, event):
        width = max(200, int(event.width / self.routes._get_widget_scaling()))
        button = int(self.restart_button.winfo_reqwidth() / self.routes._get_widget_scaling())
        for label in (self.routes, self.diagnostics):
            label.configure(wraplength=max(160, width - button - 54))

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

    def _find_in_log(self, _event):
        if self.logs_visible:
            self.log_viewer.focus_search()
            return "break"

    def show_overview(self):
        if self.log_viewer is not None:
            self.log_viewer.frame.grid_remove()
        self._main_column.grid(sticky="ns")
        self.overview.grid()
        self.logs_visible = False
        self._page_labels()

    def stop_proxy(self):
        if self.closed or self._stopping or self._on_stop is None or not (self.running() or self.restart_pending()):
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
        pending = self.restart_pending()
        ready = alive and not self._stopping and not pending and (self.listener_ready is None or self.listener_ready())
        # A live worker owns the port lifecycle even while it cannot accept clients.
        transition = ("dashboard.stopping" if self._stopping else
                      "dashboard.restart_pending" if pending else
                      "dashboard.listener_pending" if alive and not ready else None)
        response = stats.last_response if ready else None
        state = (alive, ready, self._stopping, pending, get_language())
        if state != self._proxy_controls_state or response != getattr(self, "_last_response", None):
            self._last_response = response
            title = t(transition or ("dashboard.ready" if ready else "dashboard.offline"))
            if response:
                stamp, route = response
                title = t("dashboard.last_response", at=time.strftime("%H:%M:%S", time.localtime(stamp)))
                if route:
                    title += " · " + route
            self.connection_title.configure(text=title)
        if state == self._proxy_controls_state:
            return
        self._proxy_controls_state = state
        status_color = "warning" if transition else "accent" if ready else "text_secondary"
        self.status.configure(
            text=t(transition or ("dashboard.running" if ready else "dashboard.stopped")),
            image=icon_image("activity" if transition else "check" if ready else "stop",
                             self.theme, 16, color=status_color),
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
            text=t("dashboard.stopping" if self._stopping else
                   "button.cancel" if pending else "dashboard.stop_proxy"),
            state="normal" if (alive or pending) and self._on_stop is not None and not self._stopping else "disabled",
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
                    restart_pending: Callable[[], bool] = None,
                    persist_appearance: Callable[[dict], None] = None,
                    on_icon_change: Callable[[], None] = None) -> DashboardView:
    return DashboardView(
        ctk, root, theme, config, running=running, on_telegram=on_telegram,
        on_settings=on_settings, on_restart=on_restart,
        config_path=config_path, on_close=on_close, log_source=log_source,
        on_copy=on_copy, on_update=on_update, on_stop=on_stop,
        get_diagnostics_snapshot=get_diagnostics_snapshot, on_routes=on_routes,
        get_connection_config=get_connection_config, listener_ready=listener_ready,
        restart_pending=restart_pending,
        persist_appearance=persist_appearance, on_icon_change=on_icon_change,
    )
