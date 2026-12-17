"""The sidebar badge and the independently selected application icon."""
from pathlib import Path

from PIL import Image

from ui.design import normalize_design

_icon = "emerald"


def set_app_icon(key: str) -> None:
    global _icon
    _icon = normalize_design(key)


def current_icon() -> str:
    return _icon


def icon_preview(key: str) -> Image.Image:
    from ui.icons import _app_icon
    return _app_icon(256, normalize_design(key)).copy()


def brand_image(size: int = 48):
    import customtkinter as ctk

    # PyInstaller preserves this module's location beside the bundled assets.
    with Image.open(Path(__file__).with_name("assets") / "byshadow64.png") as source:
        image = source.convert("RGBA")
    return ctk.CTkImage(light_image=image, dark_image=image, size=(size, size))
