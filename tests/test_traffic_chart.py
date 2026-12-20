import unittest
from unittest.mock import Mock

from PIL import ImageColor

from ui.ctk_theme import ctk_theme_for_platform
from ui.design import DESIGNS, current_design, set_design
from ui.traffic_chart import TrafficChart, TrafficHistory, _trace
from ui.glass import glass, lens


class SurfaceTest(unittest.TestCase):
    def test_reflections_follow_the_design_even_on_the_same_widget_type(self):
        self.addCleanup(set_design, current_design())
        widgets = {}
        for design in DESIGNS:
            set_design(design)
            widgets[design] = glass(object)
        for design, widget in widgets.items():
            self.assertEqual(widget._design, design)
            self.assertIs(widget, glass(object, design=design))
        for dark in (True, False):
            for primary in (True, False):
                samples = set()
                for design in DESIGNS:
                    overlay = lens((800, 54), 16, 1, dark, primary, primary, not primary, design)
                    samples.add(overlay.getpixel((740, 53)))
                    self.assertEqual(overlay.getpixel((400, 27))[3], 0)
                    if not primary:
                        self.assertGreater(overlay.getpixel((530, 22))[3], 0)
                self.assertEqual(len(samples), len(DESIGNS))

    def test_reflection_avoids_corners_and_preserves_center_contrast(self):
        for width, height, scale in ((716, 130, 1), (64, 34, 1.5), (11, 9, 2)):
            for dark in (True, False):
                with self.subTest(width=width, height=height, scale=scale, dark=dark):
                    image = lens((width, height), 16, scale, dark, False)
                    alpha = image.getchannel("A")
                    self.assertEqual(alpha.getpixel((0, 0)), 0)
                    self.assertGreater(alpha.getpixel((width // 2, 0)), 0)
                    if height > 30:
                        self.assertEqual(alpha.getpixel((width // 2, height // 2)), 0)


class TrafficHistoryTest(unittest.TestCase):
    def test_smoothing_keeps_measured_points_and_cannot_overshoot_irregular_samples(self):
        samples = [(1, 20), (2, 2), (9, 1), (10, 1), (10.01, 50), (41, 52), (43, 0)]
        curve = _trace(samples)
        self.assertEqual(len(curve), 4 * (len(samples) - 1) + 1)
        for i, ((x0, y0), (x1, y1)) in enumerate(zip(samples, samples[1:])):
            segment = curve[4 * i:4 * i + 5]
            self.assertEqual(segment[0], (x0, y0))
            self.assertEqual(segment[-1], (x1, y1))
            for x, y in segment:
                self.assertTrue(x0 <= x <= x1)
                self.assertTrue(min(y0, y1) <= y <= max(y0, y1))

    def test_trace_and_fill_are_both_colored_by_the_active_design(self):
        history = TrafficHistory()
        for second in (0, 30, 60):
            history.sample(second, second, second)
        for design in DESIGNS:
            theme = ctk_theme_for_platform(design)
            for series, ink, fill in ((1, theme.upload_accent, theme.upload_fill),
                                      (2, theme.accent, theme.download_fill)):
                ctk = Mock()
                chart = TrafficChart(ctk, None, theme, history, series=series, accent=ink)
                chart._width = 180
                chart.refresh()
                for mode, name in enumerate(("light_image", "dark_image")):
                    image = ctk.CTkImage.call_args.kwargs[name]
                    x = image.width * 3 // 4
                    column = [image.getpixel((x, y)) for y in range(image.height)]
                    self.assertIn(ImageColor.getrgb(ink[mode]), column)
                    # A point well below the trace is tinted towards the fill.
                    bg = ImageColor.getrgb(theme.surface_alt[mode])
                    color = ImageColor.getrgb(fill[mode])
                    pixel = column[image.height * 2 // 3]
                    self.assertNotEqual(pixel, bg)
                    for base, sample, tint in zip(bg, pixel, color):
                        self.assertLessEqual(min(base, tint), sample)
                        self.assertLessEqual(sample, max(base, tint))

    def test_initial_totals_do_not_invent_a_transfer_rate(self):
        history = TrafficHistory()
        self.assertEqual(history.sample(10000, 80000, 100), (0, 0))
        self.assertEqual(tuple(history.points), ((100, 0, 0),))

    def test_rates_use_actual_elapsed_time(self):
        history = TrafficHistory()
        history.sample(1000, 2000, 10)
        self.assertEqual(history.sample(3000, 10000, 12), (1000, 4000))

    def test_counter_reset_and_duplicate_timestamps_do_not_create_negative_or_infinite_rates(self):
        history = TrafficHistory()
        history.sample(1000, 2000, 10)
        self.assertEqual(history.sample(0, 0, 11), (0, 0))
        self.assertEqual(history.sample(100, 300, 11), (0, 0))
        self.assertEqual(len(history.points), 2)
        self.assertEqual(history.sample(100, 300, 12), (100, 300))

    def test_only_observed_samples_in_the_last_minute_are_kept(self):
        history = TrafficHistory()
        for second in range(121):
            history.sample(second * 100, second * 1000, second)
        self.assertEqual(history.points[0], (60, 100, 1000))
        self.assertEqual(history.points[-1], (120, 100, 1000))
        self.assertEqual(len(history.points), 61)


if __name__ == '__main__':
    unittest.main()
