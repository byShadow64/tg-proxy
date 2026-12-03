from __future__ import annotations

import sys

def is_windows_dark_theme() -> bool:
    if sys.platform != "win32":
        return False

    try:
        import winreg
        key = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize")
        value, _ = winreg.QueryValueEx(key, "AppsUseLightTheme")
        return value == 0
    except Exception:
        return False

def apply_windows_dark_theme() -> None:
    try:
        import ctypes
        uxtheme = ctypes.windll.uxtheme
        
        try:
            set_preferred = uxtheme[135]
            result = set_preferred(2)
            if result == 0:
                flush = uxtheme[136]
                flush()
        except Exception:
            try:
                allow_dark = uxtheme[135]
                allow_dark(True)
            except Exception:
                pass
    except Exception:
        pass


def apply_windows_titlebar_theme(window) -> None:
    """Apply the current palette to the final, mapped Tk wrapper HWND."""
    if sys.platform != "win32":
        return
    try:
        import ctypes
        from ctypes import wintypes

        ancestor = ctypes.windll.user32.GetAncestor
        ancestor.argtypes = [wintypes.HWND, wintypes.UINT]
        ancestor.restype = wintypes.HWND
        child = window.winfo_id()
        hwnd = ancestor(child, 2) or child  # GA_ROOT
        set_attribute = ctypes.windll.dwmapi.DwmSetWindowAttribute
        set_attribute.argtypes = [wintypes.HWND, wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD]
        set_attribute.restype = ctypes.c_long
        dark = wintypes.BOOL(window._get_appearance_mode() == "dark")
        # Attribute 19 covers older Windows versions, as in CustomTkinter.
        if set_attribute(hwnd, 20, ctypes.byref(dark), ctypes.sizeof(dark)) != 0:
            set_attribute(hwnd, 19, ctypes.byref(dark), ctypes.sizeof(dark))
    except (AttributeError, OSError):
        pass
