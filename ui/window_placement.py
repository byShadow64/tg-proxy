"""Fit a CustomTkinter window inside the Windows monitor's usable area."""
from __future__ import annotations

import ctypes
import sys
from ctypes import wintypes
from dataclasses import dataclass
from math import ceil, floor
from tkinter import TclError


@dataclass(frozen=True)
class _MonitorArea:
    work: tuple[int, int, int, int]
    dpi: int
    decoration: tuple[int, int]
    owner_rect: tuple[int, int, int, int] | None = None


class _MonitorInfo(ctypes.Structure):
    _fields_ = [
        ("size", wintypes.DWORD),
        ("monitor", wintypes.RECT),
        ("work", wintypes.RECT),
        ("flags", wintypes.DWORD),
    ]


def _monitor_area(window, owner) -> _MonitorArea | None:
    user = ctypes.windll.user32
    user.GetForegroundWindow.restype = wintypes.HWND
    user.MonitorFromWindow.argtypes = [wintypes.HWND, wintypes.DWORD]
    user.MonitorFromWindow.restype = wintypes.HMONITOR
    user.GetMonitorInfoW.argtypes = [wintypes.HMONITOR, ctypes.POINTER(_MonitorInfo)]
    user.GetMonitorInfoW.restype = wintypes.BOOL
    try:
        owner_hwnd = owner.winfo_id() if owner is not None and owner.winfo_viewable() else None
    except TclError:
        owner_hwnd = None
    owner_rect = None
    if owner_hwnd:
        # Tk's winfo_id is normally the client HWND. Center on the frame.
        user.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
        user.GetAncestor.restype = wintypes.HWND
        user.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
        user.GetWindowRect.restype = wintypes.BOOL
        owner_hwnd = user.GetAncestor(owner_hwnd, 2) or owner_hwnd  # GA_ROOT
        rect = wintypes.RECT()
        if user.GetWindowRect(owner_hwnd, ctypes.byref(rect)) and rect.right > rect.left and rect.bottom > rect.top:
            owner_rect = rect.left, rect.top, rect.right, rect.bottom
    hwnd = owner_hwnd or user.GetForegroundWindow() or window.winfo_id()
    monitor = user.MonitorFromWindow(hwnd, 2)  # MONITOR_DEFAULTTONEAREST
    info = _MonitorInfo(size=ctypes.sizeof(_MonitorInfo))
    if not monitor or not user.GetMonitorInfoW(monitor, ctypes.byref(info)):
        return None
    left, top, right, bottom = info.work.left, info.work.top, info.work.right, info.work.bottom
    if right <= left or bottom <= top:
        return None

    # Use the same effective monitor DPI as the pinned CustomTkinter backend.
    # The target monitor may differ from the still-withdrawn window's monitor.
    get_dpi = ctypes.windll.shcore.GetDpiForMonitor
    get_dpi.argtypes = [wintypes.HMONITOR, ctypes.c_int, ctypes.POINTER(wintypes.UINT), ctypes.POINTER(wintypes.UINT)]
    get_dpi.restype = ctypes.c_long
    dpi_x, dpi_y = wintypes.UINT(), wintypes.UINT()
    if get_dpi(monitor, 0, ctypes.byref(dpi_x), ctypes.byref(dpi_y)) != 0 or not dpi_x.value or not dpi_y.value:
        return None
    dpi = (dpi_x.value + dpi_y.value) // 2
    return _MonitorArea((left, top, right, bottom), dpi, _decoration(user, dpi), owner_rect)


def _decoration(user, dpi: int) -> tuple[int, int]:
    # Reserve the outer non-client area of a standard captioned window. The
    # resize border is conservative for our smaller non-resizable dialogs.
    adjust = getattr(user, "AdjustWindowRectExForDpi", None)
    if adjust is not None:
        adjust.argtypes = [ctypes.POINTER(wintypes.RECT), wintypes.DWORD, wintypes.BOOL, wintypes.DWORD, wintypes.UINT]
        adjust.restype = wintypes.BOOL
        rect = wintypes.RECT()
        if adjust(ctypes.byref(rect), 0x00CF0000, False, 0, dpi):  # WS_OVERLAPPEDWINDOW
            return rect.right - rect.left, rect.bottom - rect.top
    return ceil(24 * dpi / 96), ceil(52 * dpi / 96)


def _fit(area: _MonitorArea, scale: float, width: int, height: int,
         minimum: tuple[int, int] | None) -> tuple[str, tuple[int, int] | None]:
    left, top, right, bottom = area.work
    frame_width, frame_height = area.decoration
    work_width, work_height = right - left, bottom - top
    max_width = max(1, floor((work_width - frame_width) / scale))
    max_height = max(1, floor((work_height - frame_height) / scale))
    if minimum is not None:
        minimum = min(minimum[0], max_width), min(minimum[1], max_height)
        width, height = max(width, minimum[0]), max(height, minimum[1])
    width, height = min(width, max_width), min(height, max_height)
    outer_width = round(width * scale) + frame_width
    outer_height = round(height * scale) + frame_height
    owner_left, owner_top, owner_right, owner_bottom = area.owner_rect or area.work
    x = max(left, min((owner_left + owner_right - outer_width) // 2, right - outer_width))
    y = max(top, min((owner_top + owner_bottom - outer_height) // 2, bottom - outer_height))
    # Leading + signs keep negative virtual-screen coordinates absolute in Tk.
    return f"{width}x{height}+{x}+{y}", minimum


def _prepare_scale(window, dpi: int) -> float:
    from customtkinter import ScalingTracker

    target = dpi / 96
    previous = ScalingTracker.window_dpi_scaling_dict.get(window)
    if previous is not None and previous != target and not ScalingTracker.deactivate_automatic_dpi_awareness:
        # Scale the withdrawn window and its widgets for the destination
        # monitor now. The normal CTk poll updates moved windows after mapping.
        ScalingTracker.window_dpi_scaling_dict[window] = target
        ScalingTracker.update_scaling_callbacks_for_window(window)
        window._set_scaled_min_max()
    return window._get_window_scaling()


def place_toplevel(window, width: int, height: int, *, minimum: tuple[int, int] | None = None,
                   owner=None) -> None:
    """Set logical client size and native position before revealing a toplevel."""
    area = None
    if sys.platform == "win32":
        try:
            area = _monitor_area(window, owner)
        except (AttributeError, OSError):
            pass
    if area is None:
        x = (window.winfo_screenwidth() - width) // 2
        y = (window.winfo_screenheight() - height) // 2
        geometry = f"{width}x{height}+{x}+{y}"
    else:
        geometry, minimum = _fit(area, _prepare_scale(window, area.dpi), width, height, minimum)
    if minimum is not None:
        window.minsize(*minimum)
    window.geometry(geometry)
