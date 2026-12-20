"""Traffic visualization backed only by observed proxy byte counters."""
from __future__ import annotations

from collections import deque

from PIL import Image, ImageChops, ImageDraw


_CHART_HEIGHT = 62


def _trace(points):
    """Monotone cubic interpolation, preserving each recorded peak and dip."""
    slopes = [(b[1] - a[1]) / (b[0] - a[0]) for a, b in zip(points, points[1:])]
    tangents = [slopes[0]]
    for left, right in zip(slopes, slopes[1:]):
        tangents.append(2 * left * right / (left + right) if left * right > 0 else 0)
    tangents.append(slopes[-1])
    curve = [points[0]]
    for index, ((x1, y1), (x2, y2)) in enumerate(zip(points, points[1:])):
        dx = x2 - x1
        for t in (.25, .5, .75, 1.0):
            u = 1 - t
            y = y1 + (y2 - y1) * (3 - 2 * t) * t * t
            y += dx * t * u * (u * tangents[index] - t * tangents[index + 1])
            curve.append((x1 + dx * t, y))
    return curve


class TrafficHistory:
    def __init__(self, duration=60.0):
        self.duration = duration
        self.points = deque()
        self._previous = None
        self.rates = (0.0, 0.0)

    def sample(self, uploaded, downloaded, now):
        if self._previous is not None:
            timestamp, old_up, old_down = self._previous
            elapsed = now - timestamp
            if elapsed <= 0:
                return self.rates
            self.rates = (max(0, uploaded - old_up) / elapsed,
                          max(0, downloaded - old_down) / elapsed)
        self._previous = (now, uploaded, downloaded)
        self.points.append((now, *self.rates))
        while self.points and self.points[0][0] < now - self.duration:
            self.points.popleft()
        return self.rates


class TrafficChart:
    def __init__(self, ctk, parent, theme, history, *, series, accent, background=None):
        self.ctk, self.theme, self.history = ctk, theme, history
        self.series, self.accent = series, accent
        self.background = background or theme.surface_alt
        self.frame = ctk.CTkFrame(parent, height=_CHART_HEIGHT, fg_color=self.background, corner_radius=0)
        self.frame.pack_propagate(False)
        self.label = ctk.CTkLabel(self.frame, text="", height=1, width=1)
        self.label.pack(fill="both", expand=True)
        self._width, self._image, self._render_key = 0, None, None
        self.frame.bind("<Configure>", self._resize, add="+")

    def _resize(self, event):
        width = max(1, int(event.width / self.frame._get_widget_scaling()))
        if width != self._width:
            self._width = width
            self.refresh()

    @staticmethod
    def _color(token, mode):
        return token[mode] if isinstance(token, (tuple, list)) else token

    def refresh(self):
        if self._width < 12:
            return
        width, height, scale = self._width, _CHART_HEIGHT, 2
        points = tuple((moment[0], moment[self.series]) for moment in self.history.points)
        peak = max((sample for _, sample in points), default=0)
        render_key = (width, self.history.duration, points if peak else ())
        if render_key == self._render_key:
            return
        ceiling = max(1.0, 1.1 * peak)

        def render(mode):
            def color(token):
                return self._color(token, mode)
            background = color(self.background)
            image = Image.new("RGB", (width * scale, height * scale), background)
            draw = ImageDraw.Draw(image)
            left, right = 0, image.width - 5 * scale
            top, bottom = 4 * scale, (height - 6) * scale
            guide = color(self.theme.glass_edge)
            middle = (top + bottom) // 2
            for x in range(left, right, 7 * scale):
                draw.line((x, middle, x + 2 * scale, middle), fill=guide, width=scale)
            draw.line((left, bottom, right, bottom), fill=guide, width=scale)
            for step in (1, 2, 3):
                x = right * step // 4
                draw.line((x, bottom, x, bottom + 3 * scale), fill=guide, width=scale)
            if len(points) < 2 or not peak:
                return image
            end = points[-1][0]
            coordinates = [
                (left + (stamp - end + self.history.duration) / self.history.duration * (right - left),
                 bottom - (sample / ceiling) * (bottom - top))
                for stamp, sample in points
            ]
            curve = _trace(coordinates)
            line_color = color(self.accent)
            # The fill and the high-contrast trace use separate shades of the same hue.
            area_color = color(self.theme.upload_fill if self.series == 1 else self.theme.download_fill)
            area = Image.new("L", image.size)
            ImageDraw.Draw(area).polygon([(curve[0][0], bottom), *curve, (curve[-1][0], bottom)], fill=255)
            fade = Image.linear_gradient("L").transpose(Image.Transpose.FLIP_TOP_BOTTOM).resize(image.size)
            fade = fade.point(lambda value: round(4 + value * (.44 if mode else .38)))
            image.paste(area_color, (0, 0, image.width, image.height), ImageChops.multiply(area, fade))
            draw.line(curve, fill=line_color, width=2 * scale, joint="curve")
            x, y = curve[-1]
            r = 4 * scale
            draw.ellipse((x - r, y - r, x + r, y + r), fill=line_color, outline=background, width=scale)
            return image

        self._image = self.ctk.CTkImage(light_image=render(0), dark_image=render(1), size=(width, height))
        self.label.configure(image=self._image)
        self._render_key = render_key
