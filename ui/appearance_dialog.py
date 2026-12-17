"""Independent desktop style, app icon and light/dark mode preferences."""
from __future__ import annotations

from functools import lru_cache
from tkinter import messagebox

from PIL import Image, ImageColor, ImageDraw, ImageFilter

from ui import branding
from ui.ctk_controls import create_action_button, create_label
from ui.ctk_theme import (
    create_ctk_toplevel, ctk_theme_for_platform, enable_ctk_button_keyboard,
    glass_panel, main_content_frame, present_ctk_dialog,
)
from ui.design import DESIGNS, normalize_design
from ui.i18n import t
from ui.icons import icon_image
from ui.settings import prepare_settings
from ui.window_placement import place_toplevel

_MODES = ("auto", "light", "dark")


def appearance_values(config):
    mode = config.get("appearance")
    return {
        "appearance": mode if mode in _MODES else "auto",
        "design": normalize_design(config.get("design")),
        "app_icon": normalize_design(config.get("app_icon")),
    }


@lru_cache(maxsize=8)
def _style_preview(key, dark):
    """Render the folded wing and the actual light/dark palette of each card."""
    theme = ctk_theme_for_platform(key)
    base, glow = theme.glass_glow[dark], theme.ambient_color[dark]
    edge, fold = theme.ambient_wing[dark], theme.accent[dark]
    gradient = Image.new("RGB", (2, 2))
    gradient.putdata([ImageColor.getrgb(color) for color in (glow, base, theme.surface_alt[dark], glow)])
    size = (324, 186)
    image = gradient.resize(size, Image.Resampling.BILINEAR).convert("RGBA")
    wing = Image.new("RGBA", size)
    draw = ImageDraw.Draw(wing)
    tip, left, inner, tail = (248, 26), (76, 86), (140, 108), (147, 160)
    draw.polygon([left, tip, inner], fill=edge)
    draw.polygon([inner, tip, tail], fill=glow)
    draw.polygon([tail, (160, 115), (181, 133)], fill=fold)
    draw.polygon([(160, 115), tip, (208, 154)], fill=fold)
    draw.line([left, tip, (208, 154), (160, 115), tail, inner, left], fill="white", width=3)
    draw.line([inner, tip, (160, 115)], fill="white", width=2)
    image.alpha_composite(wing.filter(ImageFilter.GaussianBlur(radius=18)))
    image.alpha_composite(wing)
    mask = Image.new("L", size)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, 323, 185), radius=29, fill=255)
    image.putalpha(mask)
    return image


class AppearanceDialog:
    def __init__(self, ctk, owner, theme, config, *, persist, on_saved):
        self.ctk, self.owner, self.theme = ctk, owner, theme
        self.config, self.persist, self.on_saved = config, persist, on_saved
        self.initial = appearance_values(config)
        self.values = self.initial.copy()
        self.buttons = {}
        self.window = create_ctk_toplevel(
            ctk, title=f"TG Proxy — {t('appearance.title')}", width=666, height=506,
            theme=theme, topmost=False, defer_show=True, resizable=True,
        )
        self.window.protocol("WM_DELETE_WINDOW", self.cancel)
        self.window.bind("<Escape>", lambda _event: self.cancel())
        frame = main_content_frame(ctk, self.window, theme, padx=18, pady=16)
        actions = ctk.CTkFrame(frame, fg_color="transparent")
        actions.pack(side="bottom", fill="x", pady=(14, 0))
        self.save_button = create_action_button(
            ctk, actions, theme, primary=True, text=t("button.save"), width=136, border_width=0,
            image=icon_image("check", theme, 16, color="on_accent"), command=self.save,
        )
        self.save_button.pack(side="right", padx=(10, 0))
        create_action_button(ctk, actions, theme, text=t("button.cancel"), width=108,
                             command=self.cancel).pack(side="right")
        create_action_button(
            ctk, actions, theme, text=t("appearance.reset"), width=112, border_width=0,
            fg_color="transparent", image=icon_image("restart", theme, 15), command=self.reset,
        ).pack(side="left")
        panel = glass_panel(ctk, frame, theme, radius=18)
        panel.pack(fill="both", expand=True)
        body = ctk.CTkScrollableFrame(
            panel, fg_color="transparent", corner_radius=0, scrollbar_button_color=theme.field_border,
            scrollbar_button_hover_color=theme.text_secondary,
        )
        body.pack(fill="both", expand=True, padx=16, pady=12)

        def fit_scrollbar(_event):
            if body.winfo_reqheight() > body._parent_canvas.winfo_height():
                body._scrollbar.grid()
            else:
                body._scrollbar.grid_remove()

        body._parent_canvas.bind("<Configure>", fit_scrollbar, add="+")
        body.bind("<Configure>", fit_scrollbar, add="+")
        heading = ctk.CTkFrame(body, fg_color="transparent")
        heading.pack(anchor="w", pady=(0, 10))
        ctk.CTkLabel(heading, text="", image=icon_image("palette", theme, 23, color="accent"),
                     width=23).pack(side="left", padx=(0, 9))
        create_label(ctk, heading, theme, t("appearance.title"), size=22, bold=True,
                     secondary=False, height=32).pack(side="left")
        self._row(body, "appearance", _MODES, height=40)
        for group, title, height in (("design", "appearance.style", 108),
                                     ("app_icon", "appearance.icon", 100)):
            create_label(ctk, body, theme, t(title), size=15, bold=True, secondary=False,
                         height=24).pack(anchor="w", pady=(14, 6))
            self._row(body, group, DESIGNS, height=height)
        self._highlight()
        place_toplevel(self.window, 666, 506, minimum=(572, 350), owner=owner)

    def present(self):
        present_ctk_dialog(self.window, owner=self.owner, controls=(self.save_button,))

    def _row(self, parent, group, keys, *, height):
        ctk, theme = self.ctk, self.theme
        row = ctk.CTkFrame(parent, fg_color="transparent")
        row.pack(fill="x")
        row.grid_columnconfigure(tuple(range(len(keys))), weight=1, uniform=group)
        self.buttons[group] = {}
        for column, key in enumerate(keys):
            image = None
            if group == "design":
                image = ctk.CTkImage(light_image=_style_preview(key, False),
                                     dark_image=_style_preview(key, True), size=(108, 62))
            elif group == "app_icon":
                image = ctk.CTkImage(light_image=branding.icon_preview(key), size=(54, 54))
            button = ctk.CTkButton(
                row, text="", image=image, compound="top", width=1, height=height,
                font=(theme.ui_font_family, 13, "bold"), corner_radius=13, border_width=1,
                border_color=theme.glass_edge, border_spacing=5,
                command=lambda choice=key: self.select(group, choice),
            )
            padding = (4 if column else 0, 4 if column < len(keys) - 1 else 0)
            button.grid(row=0, column=column, sticky="ew", padx=padding)
            enable_ctk_button_keyboard(button, focus_color=theme.text_primary)
            self.buttons[group][key] = button

        if group == "design":
            def fit_previews(event):
                cell_width = int(event.width / row._get_widget_scaling() / len(keys))
                width = max(56, min(108, cell_width - 36))
                size = (width, round(width * 62 / 108))
                for card in self.buttons["design"].values():
                    preview = card.cget("image")
                    if preview.cget("size") != size:
                        preview.configure(size=size)

            row.bind("<Configure>", fit_previews, add="+")

    def _highlight(self):
        selected = ctk_theme_for_platform(self.values["design"])
        for group, buttons in self.buttons.items():
            for key, button in buttons.items():
                label = t("appearance.system" if key == "auto" else f"appearance.{key}")
                active = key == self.values[group]
                button.configure(
                    text=("✓  " if active else "") + label,
                    fg_color=selected.accent_fill if active else self.theme.field_bg,
                    hover_color=selected.accent_hover if active else self.theme.secondary_hover,
                    text_color=selected.on_accent if active else self.theme.text_primary,
                )
        self.save_button.configure(
            fg_color=selected.accent_fill, hover_color=selected.accent_hover,
            text_color=selected.on_accent, image=icon_image("check", selected, 16, color="on_accent"),
        )
        self.save_button.set_glass_design(selected.design)

    def select(self, group, key):
        self.values[group] = key
        self._highlight()
        if group == "appearance":
            self._preview_mode(key)

    def _preview_mode(self, mode):
        self.ctk.set_appearance_mode("system" if mode == "auto" else mode)
        # Native titlebar redraws temporarily withdraw owned CTk dialogs.
        self.present()

    def reset(self):
        self.values = appearance_values({})
        self._highlight()
        self._preview_mode("auto")

    def cancel(self):
        self.window.destroy()
        if self.values["appearance"] != self.initial["appearance"]:
            mode = appearance_values(self.config)["appearance"]
            self.ctk.set_appearance_mode("system" if mode == "auto" else mode)

    def save(self):
        # A modeless Settings window may have saved unrelated edits in the meantime.
        edits = {key: value for key, value in self.values.items() if value != self.initial[key]}
        change = prepare_settings(self.config, edits, {})
        if change.changed_keys:
            try:
                self.persist(change.config)
            except (OSError, ValueError, TypeError):
                messagebox.showerror(t("app.error_title"), t("appearance.save_failed"), parent=self.window)
                return
            self.config.update(edits)
        self.window.destroy()
        if change.changed_keys:
            self.on_saved(change.changed_keys)
