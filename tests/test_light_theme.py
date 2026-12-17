"""Contrast of desktop CTk colours across designs and OS appearance modes."""
import unittest
from collections import defaultdict
from unittest.mock import Mock, patch

from PIL import ImageColor

from ui.ctk_controls import create_action_button
from ui.ctk_theme import (
    DESIGNS, apply_ctk_appearance, ctk_theme_for_platform, normalize_design, set_design,
)


def luminance(color):
    def linear(channel):
        x = channel / 255
        return x / 12.92 if x <= 0.04045 else ((x + 0.055) / 1.055) ** 2.4

    r, g, b = map(linear, ImageColor.getrgb(color))
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


class DesignTest(unittest.TestCase):
    def setUp(self):
        self.addCleanup(set_design, ctk_theme_for_platform().design)

    def test_unknown_or_missing_design_uses_original_green(self):
        for value in (None, 42, [], {}, "unknown", ""):
            with self.subTest(value=value):
                set_design(value)
                self.assertEqual(normalize_design(value), "emerald")
                self.assertEqual(ctk_theme_for_platform().accent, ("#006A54", "#59F4AD"))

    def test_preview_and_appearance_mode_leave_active_design_unchanged(self):
        ctk = Mock()
        ctk.ThemeManager.theme = defaultdict(dict)
        self.assertEqual(DESIGNS, ("emerald", "sapphire", "pearl", "amber"))
        for design in DESIGNS:
            set_design(design)
            for mode, expected in (("auto", "system"), ("light", "Light"), ("dark", "Dark")):
                with self.subTest(design=design, mode=mode):
                    for preview in DESIGNS:
                        self.assertEqual(ctk_theme_for_platform(preview).design, preview)
                    apply_ctk_appearance(ctk, mode)
                    ctk.set_appearance_mode.assert_called_with(expected)
                    theme = ctk_theme_for_platform()
                    self.assertEqual(theme.design, design)
                    self.assertEqual(ctk.ThemeManager.theme["CTk"]["fg_color"], theme.bg)
                    self.assertEqual(ctk.ThemeManager.theme["CTkButton"]["fg_color"], theme.accent_fill)


class ThemeContrastTest(unittest.TestCase):
    themes = tuple(map(ctk_theme_for_platform, DESIGNS))

    def assert_contrast(self, ink, background, minimum=4.5):
        for mode in (0, 1):
            low, high = sorted((luminance(ink[mode]), luminance(background[mode])))
            self.assertGreaterEqual((high + 0.05) / (low + 0.05), minimum,
                                    f"{ink[mode]} on {background[mode]}")

    def test_text_on_cards_fields_and_selected_controls(self):
        for t in self.themes:
            with self.subTest(design=t.design):
                for background in (t.bg, t.surface, t.surface_alt, t.sidebar_bg, t.field_bg,
                                   t.code_bg, t.glass_glow, t.accent_soft, t.selected_hover,
                                   t.field_hover, t.secondary_hover):
                    for ink in (t.text_primary, t.text_secondary, t.text_muted, t.accent):
                        self.assert_contrast(ink, background)
                for ink in (t.warning, t.danger, t.success):
                    self.assert_contrast(ink, t.surface)
                    self.assert_contrast(ink, t.code_bg)
                self.assert_contrast(t.warning, t.warning_bg)
                self.assert_contrast(t.danger, t.surface_alt)
                self.assert_contrast(t.upload_accent, t.surface_alt)

    def test_action_text_in_normal_hover_and_disabled_states(self):
        # Inspect the constructor options without creating a native Tk root.
        with patch("ui.ctk_controls.glass") as glass, patch("ui.ctk_controls.enable_ctk_button_keyboard"):
            for theme in self.themes:
                for primary in (False, True):
                    create_action_button(glass, None, theme, primary=primary)
                    style = glass.return_value.call_args.kwargs
                    self.assert_contrast(style["text_color"], style["fg_color"])
                    self.assert_contrast(style["text_color"], style["hover_color"])
                    self.assert_contrast(style["text_color_disabled"], style["fg_color"])
                    for mode in (0, 1):
                        self.assertNotEqual(style["text_color"][mode], style["text_color_disabled"][mode])
                        self.assertNotEqual(style["fg_color"][mode], style["hover_color"][mode])

    def test_control_outlines_and_focus_are_visible(self):
        for t in self.themes:
            for background in (t.field_bg, t.surface, t.surface_alt, t.bg):
                self.assert_contrast(t.field_border, background, 3)
                self.assert_contrast(t.accent, background, 3)
            for mode in (0, 1):
                self.assertNotEqual(t.selected_hover[mode], t.secondary_hover[mode])
