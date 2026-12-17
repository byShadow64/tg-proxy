"""Static optical edges for CustomTkinter surfaces.

The drawing lives in the widget's existing canvas, behind its real text,
icons and controls. Only small PIL masks are shared across windows. Tk images
belong to one interpreter and are discarded with their widget.
"""
from __future__ import annotations

from functools import lru_cache
from math import exp, hypot
from typing import NamedTuple

from PIL import Image, ImageChops, ImageColor, ImageTk

from ui.design import current_design, normalize_design


class _Optics(NamedTuple):
    # Corner lights run left-to-right, top-to-bottom. The lower right
    # reflection on raised controls catches a little more light.
    panel: tuple[str, str, str, str]
    primary: tuple[str, str, str, str]
    raised_tip: str
    ambient: str


_LIGHTS = {
    "emerald": (
        _Optics(("#FFFFFF", "#E0FFFC", "#B1D2E0", "#70C8C9"),
                ("#CBFFEC", "#1CB7A6", "#003F35", "#025F5C"), "#70C8C9", "#24C5AD"),
        _Optics(("#D7FFE3", "#66F4C2", "#2EFC9E", "#18E2BE"),
                ("#F8FFFD", "#A8FFE5", "#00A478", "#00C595"), "#44FFCB", "#23EDAA"),
    ),
    "sapphire": (
        _Optics(("#FFFFFF", "#E3F8FF", "#88B2F6", "#537EFF"),
                ("#CBFAFF", "#59A9FF", "#001A7D", "#187AFF"), "#459DFF", "#498BFF"),
        _Optics(("#DAEEFF", "#7BBAFF", "#356FFF", "#3985FF"),
                ("#F2FEFF", "#82CFFF", "#003BDB", "#177CFF"), "#64CFFF", "#2075FF"),
    ),
    "pearl": (
        _Optics(("#FFFFFF", "#FFFCFF", "#B49AE8", "#956AF3"),
                ("#FEF0FF", "#CB8BFF", "#5F20AD", "#A25CFF"), "#AA74FF", "#AA74FF"),
        _Optics(("#FFF2FF", "#D7A6FF", "#904BFF", "#B666FF"),
                ("#FFF8FF", "#FFDEFF", "#6F2DBF", "#B152EB"), "#E5A4FF", "#AF61FF"),
    ),
    "amber": (
        _Optics(("#FFFFFF", "#FFF2DF", "#EBAB7F", "#E57229"),
                ("#FFF2D6", "#FFA455", "#802500", "#E45105"), "#FF924D", "#FF9041"),
        _Optics(("#FFEADC", "#F8B592", "#CF6C36", "#FA7D31"),
                ("#FFF9D8", "#FFCD8A", "#BB3E00", "#FF6A09"), "#FFB584", "#FF761E"),
    ),
}


@lru_cache(maxsize=24)
def _corner_lights(optics, raised, primary):
    colors = optics.primary if primary else optics.panel
    if raised and not primary:
        colors = (*colors[:3], optics.raised_tip)
    light = Image.new("RGB", (2, 2))
    light.putdata(tuple(map(ImageColor.getrgb, colors)))
    return light


@lru_cache(maxsize=32)
def _corner(radius, depth, line):
    """Distance from a rounded corner to its inner face, sampled in pixels."""
    data = bytearray()
    for y in range(radius):
        for x in range(radius):
            inside = radius - hypot(radius - x - .5, radius - y - .5)
            # A bright, fine rim falls away into a more diffuse inner lens.
            amount = max(0, 1 - inside / depth) ** 2
            edge = max(0, min(1, line + .6 - inside))
            data.append(round(255 * min(1, .6 * amount + .78 * edge) *
                              max(0, min(1, inside + .5))))
    return Image.frombytes("L", (radius, radius), bytes(data))


def _rim(size, radius, depth, line):
    """Stretch only the straight edges, keeping the corners sharp at any DPI."""
    width, height = size
    result = Image.new("L", size)
    corner = _corner(radius, depth, line)
    edge = corner.crop((radius - 1, 0, radius, radius))
    if width > radius * 2:
        strip = edge.resize((width - 2 * radius, radius))
        result.paste(strip, (radius, 0))
        result.paste(strip.transpose(Image.Transpose.FLIP_TOP_BOTTOM), (radius, height - radius))
    if height > radius * 2:
        strip = edge.transpose(Image.Transpose.TRANSPOSE).resize((radius, height - 2 * radius))
        result.paste(strip, (0, radius))
        result.paste(strip.transpose(Image.Transpose.FLIP_LEFT_RIGHT), (width - radius, radius))
    result.paste(corner, (0, 0))
    result.paste(corner.transpose(Image.Transpose.FLIP_LEFT_RIGHT), (width - radius, 0))
    result.paste(corner.transpose(Image.Transpose.FLIP_TOP_BOTTOM), (0, height - radius))
    result.paste(corner.transpose(Image.Transpose.ROTATE_180), (width - radius, height - radius))
    return result


@lru_cache(maxsize=1)
def _ambient_light():
    """Diffuse light through the empty area of the dashboard header."""
    data = bytearray()
    for row in range(48):
        y = row / 47
        axis = .66 + .14 * (y - .45) ** 2
        for column in range(128):
            x = column / 127
            d = x - axis
            reflection = exp(-((d / .019) ** 2)) * (1 - y)
            glow = exp(-((d / .068) ** 2) - ((y - .34) / .48) ** 2)
            data.append(round(29 * reflection + 41 * glow))
    return Image.frombytes("L", (128, 48), bytes(data))


def lens(size, radius, scale, dark, raised, primary=False, ambient=False, design="emerald"):
    """A transparent overlay. The flat center preserves native text contrast."""
    design = normalize_design(design)
    radius = max(1, min(round(radius * scale), min(size) // 2))
    depth = 12 if raised else 20 if design == "emerald" else 15
    rim = _rim(size, radius, min(radius, depth * scale), scale)
    lighting = Image.new("L", (8, 3))
    lighting.putdata((
        84, 105, 57, 34, 20, 33, 54, 72,
        34, 24, 21, 14, 14, 24, 31, 36,
        46, 34, 26, 32, 48, 69, 84, 105,
    ))
    if design != "emerald":
        # A narrower, brighter rim leaves room for opaque native labels.
        lighting = lighting.point(lambda x: x * 1.45)
    if raised:
        lighting = lighting.point(lambda x: 24 + x * .93)
    if primary:
        lighting = lighting.point(lambda x: 60 + x * 1.35)
    strength = ImageChops.multiply(rim, lighting.resize(size))
    optics = _LIGHTS[design][dark]
    surface = _corner_lights(optics, raised, primary).resize(size)
    surface.putalpha(strength)
    # Keep the wash away from opaque controls as the viewport narrows.
    amount = max(0, min(1, (size[0] / scale - 710) / 58))
    if ambient and amount:
        wash = Image.new("RGB", size, optics.ambient)
        wash.putalpha(_ambient_light().point(lambda v: v * amount).resize(size))
        surface = Image.alpha_composite(wash, surface)
    return surface


class _Glass:
    _reflection = None
    _reflection_key = None
    _hovering = False

    def _draw(self, no_color_updates=False):
        super()._draw(no_color_updates)
        self._reflect()

    def set_glass_design(self, design):
        """Retint a preview without applying the pending theme to other windows."""
        self._design = normalize_design(design)
        self._reflect()

    def _reflect(self):
        scale = self._get_widget_scaling()
        size = round(self._current_width * scale), round(self._current_height * scale)
        raised = hasattr(self, "_hover_color")
        # Native CTk still paints focus rings, disabled controls and the
        # background. Avoid expensive full-size photos on giant scroll areas.
        if (min(size) < 8 or size[0] * size[1] > 1800000 or not self._corner_radius
                or self._fg_color == "transparent" and not self._hovering
                or raised and self._state == "disabled"):
            if self._reflection is not None:
                self._canvas.delete("lens")
                self._reflection = self._reflection_key = None
            return
        key = (size, self._corner_radius, scale, self._get_appearance_mode() == "dark",
               raised, self._primary, self._ambient, self._design)
        if key != self._reflection_key:
            self._reflection = ImageTk.PhotoImage(lens(*key), master=self._canvas)
            self._canvas.delete("lens")
            self._canvas.create_image(0, 0, anchor="nw", image=self._reflection, tags="lens")
            self._reflection_key = key
        self._canvas.tag_raise("lens")
        if getattr(self, "_keyboard_focus", False):
            self._canvas.tag_raise("border_parts")

    def _on_enter(self, event=None):
        super()._on_enter(event)
        self._hovering = True
        self._reflect()

    def _on_leave(self, event=None):
        super()._on_leave(event)
        self._hovering = False
        self._reflect()

    def destroy(self):
        self._reflection = None
        super().destroy()


def glass(widget, *, primary=False, ambient=False, design=None):
    """Keep the original tint on existing windows and independent previews."""
    key = current_design() if design is None else normalize_design(design)
    return _glass_class(widget, primary, ambient, key)


@lru_cache(maxsize=32)
def _glass_class(widget, primary, ambient, design):
    class GlassWidget(_Glass, widget):
        _primary = primary
        _ambient = ambient
        _design = design

    return GlassWidget
