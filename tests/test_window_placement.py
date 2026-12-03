import ctypes
import unittest
from ctypes import wintypes
from unittest.mock import Mock, call, patch

from ui import window_placement as placement


class WindowPlacementTest(unittest.TestCase):
    def test_normal_dpi_preserves_default_and_minimum_sizes(self):
        area = placement._MonitorArea((0, 0, 1920, 1040), 96, (16, 40))
        self.assertEqual(
            placement._fit(area, 1, 1080, 760, (860, 640)),
            ("1080x760+412+120", (860, 640)),
        )
        self.assertEqual(
            placement._fit(area, 1, 680, 680, (560, 560)),
            ("680x680+612+160", (560, 560)),
        )

    def test_fhd_with_high_dpi_fits_initial_window_and_clamps_minimum(self):
        area = placement._MonitorArea((0, 0, 1920, 1040), 144, (24, 60))
        self.assertEqual(
            placement._fit(area, 1.5, 1080, 760, (860, 640)),
            ("1080x653+138+0", (860, 640)),
        )
        self.assertEqual(
            placement._fit(area, 1.5, 680, 680, (560, 560)),
            ("680x653+438+0", (560, 560)),
        )
        higher_dpi = placement._MonitorArea((0, 0, 1920, 1040), 168, (28, 70))
        self.assertEqual(
            placement._fit(higher_dpi, 1.75, 1080, 760, (860, 640)),
            ("1080x554+1+0", (860, 554)),
        )

    def test_negative_monitor_origin_uses_absolute_pixel_offsets(self):
        area = placement._MonitorArea((-1830, -1060, -30, -24), 120, (22, 44))
        window, owner = Mock(), Mock()
        with patch.object(placement.sys, "platform", "win32"), \
                patch.object(placement, "_monitor_area", return_value=area) as monitor, \
                patch.object(placement, "_prepare_scale", return_value=1.25) as prepare:
            placement.place_toplevel(window, 680, 680, minimum=(560, 560), owner=owner)
        monitor.assert_called_once_with(window, owner)
        prepare.assert_called_once_with(window, 120)
        self.assertEqual(window.mock_calls, [
            call.minsize(560, 560),
            call.geometry("680x680+-1366+-989"),
        ])

    def test_owner_center_is_used_and_clamped_at_the_screen_edges(self):
        area = placement._MonitorArea((0, 0, 2560, 1400), 96, (16, 40), (163, 128, 1259, 928))
        self.assertEqual(placement._fit(area, 1, 680, 680, (560, 560)),
                         ("680x680+363+168", (560, 560)))
        edge = placement._MonitorArea((-1920, -900, -20, 0), 96, (16, 40), (-420, -180, -10, 0))
        self.assertEqual(placement._fit(edge, 1, 680, 680, (560, 560)),
                         ("680x680+-716+-720", (560, 560)))

    def test_visible_owner_monitor_takes_priority_over_foreground_monitor(self):
        window, owner, native = Mock(), Mock(), Mock()
        owner.winfo_viewable.return_value = True
        owner.winfo_id.return_value = 0x100000001
        user = native.user32
        user.GetForegroundWindow.return_value = 123
        user.MonitorFromWindow.return_value = 0x200000001
        user.GetAncestor.return_value = 0x300000001

        def window_rect(_hwnd, ref):
            rect = ctypes.cast(ref, ctypes.POINTER(wintypes.RECT)).contents
            rect.left, rect.top, rect.right, rect.bottom = -1820, 80, -1020, 880
            return True

        def monitor_info(_monitor, ref):
            ctypes.cast(ref, ctypes.POINTER(placement._MonitorInfo)).contents.work = wintypes.RECT(-1920, 0, 0, 1030)
            return True

        def effective_dpi(_monitor, _type, dpi_x, dpi_y):
            for pointer in dpi_x, dpi_y:
                ctypes.cast(pointer, ctypes.POINTER(wintypes.UINT)).contents.value = 144
            return 0

        def decoration(ref, *_args):
            rect = ctypes.cast(ref, ctypes.POINTER(wintypes.RECT)).contents
            rect.left, rect.top, rect.right, rect.bottom = -12, -46, 12, 12
            return True

        user.GetWindowRect.side_effect = window_rect
        user.GetMonitorInfoW.side_effect = monitor_info
        native.shcore.GetDpiForMonitor.side_effect = effective_dpi
        user.AdjustWindowRectExForDpi.side_effect = decoration
        with patch.object(ctypes, "windll", native, create=True):
            self.assertEqual(placement._monitor_area(window, owner), placement._MonitorArea(
                (-1920, 0, 0, 1030), 144, (24, 58), (-1820, 80, -1020, 880)))
            user.GetAncestor.assert_called_once_with(0x100000001, 2)
            user.MonitorFromWindow.assert_called_once_with(0x300000001, 2)
            self.assertIs(user.MonitorFromWindow.restype, wintypes.HMONITOR)
            user.GetForegroundWindow.assert_not_called()
            owner.winfo_viewable.return_value = False
            self.assertIsNotNone(placement._monitor_area(window, owner))
            user.MonitorFromWindow.assert_called_with(123, 2)

    def test_hidden_window_scale_is_synced_to_destination_before_geometry(self):
        window, tracker = Mock(), Mock()
        window._get_window_scaling.return_value = 1.5
        tracker.window_dpi_scaling_dict = {window: 1.0}
        tracker.deactivate_automatic_dpi_awareness = False
        with patch("customtkinter.ScalingTracker", tracker):
            self.assertEqual(placement._prepare_scale(window, 144), 1.5)
            self.assertEqual(placement._prepare_scale(window, 144), 1.5)
        self.assertEqual(tracker.window_dpi_scaling_dict[window], 1.5)
        tracker.update_scaling_callbacks_for_window.assert_called_once_with(window)
        window._set_scaled_min_max.assert_called_once_with()

    def test_unavailable_native_info_uses_existing_screen_centering(self):
        window = Mock()
        window.winfo_screenwidth.return_value = 1920
        window.winfo_screenheight.return_value = 1080
        with patch.object(placement.sys, "platform", "win32"), \
                patch.object(placement, "_monitor_area", side_effect=OSError):
            placement.place_toplevel(window, 680, 680)
        window.geometry.assert_called_once_with("680x680+620+200")
        window.minsize.assert_not_called()
