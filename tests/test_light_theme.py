"""Contrast of real CTk colour pairs on the desktop light surfaces."""
import unittest
from unittest.mock import patch

from PIL import ImageColor

from ui.ctk_controls import create_action_button
from ui.ctk_theme import CtkTheme
from ui.dashboard import UPLOAD_ACCENT


def luminance(color):
    def linear(channel):
        x = channel / 255
        return x / 12.92 if x <= 0.04045 else ((x + 0.055) / 1.055) ** 2.4

    r, g, b = map(linear, ImageColor.getrgb(color))
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


class LightThemeTest(unittest.TestCase):
    theme = CtkTheme()

    def assert_contrast(self, ink, background, minimum=4.5):
        low, high = sorted((luminance(ink[0]), luminance(background[0])))
        self.assertGreaterEqual((high + 0.05) / (low + 0.05), minimum,
                                f"{ink[0]} on {background[0]}")

    def test_text_on_cards_fields_and_selected_controls(self):
        t = self.theme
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
        self.assert_contrast(UPLOAD_ACCENT, t.surface_alt)

    def test_action_text_in_normal_hover_and_disabled_states(self):
        # Inspect the constructor options without creating a native Tk root.
        with patch("ui.ctk_controls.glass") as glass, patch("ui.ctk_controls.enable_ctk_button_keyboard"):
            for primary in (False, True):
                create_action_button(glass, None, self.theme, primary=primary)
                style = glass.return_value.call_args.kwargs
                self.assert_contrast(style["text_color"], style["fg_color"])
                self.assert_contrast(style["text_color"], style["hover_color"])
                self.assert_contrast(style["text_color_disabled"], style["fg_color"])
                self.assertNotEqual(style["text_color"][0], style["text_color_disabled"][0])
                self.assertNotEqual(style["fg_color"][0], style["hover_color"][0])

    def test_control_outlines_and_focus_are_visible(self):
        t = self.theme
        for background in (t.field_bg, t.surface, t.surface_alt, t.bg):
            self.assert_contrast(t.field_border, background, 3)
            self.assert_contrast(t.accent, background, 3)
        self.assertNotEqual(t.selected_hover[0], t.secondary_hover[0])
