"""Traffic visualization backed only by observed proxy byte counters."""
from __future__ import annotations

from collections import deque

from PIL import Image, ImageColor, ImageDraw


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
    def __init__(self, ctk, parent, theme, history, *, series, accent):
        self.ctk, self.theme, self.history = ctk, theme, history
        self.series, self.accent = series, accent
        self.frame = ctk.CTkFrame(parent, height=52, fg_color=theme.surface_alt, corner_radius=0)
        self.frame.pack_propagate(False)
        self.label = ctk.CTkLabel(self.frame, text="", height=1, width=1)
        self.label.pack(fill="both", expand=True)
        self._width, self._image = 0, None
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
        if self._width < 1:
            return
        width, height, scale = self._width, 52, 2
        points = tuple(self.history.points)
        ceiling = max(1.0, 1.2 * max((moment[self.series] for moment in points), default=0))

        def render(mode):
            def color(token):
                return self._color(token, mode)
            background = color(self.theme.surface_alt)
            image = Image.new("RGB", (width * scale, height * scale), background)
            draw = ImageDraw.Draw(image)
            left, right = 0, image.width - 1
            top, bottom = 3 * scale, (height - 4) * scale
            for ratio in (0.5, 1):
                y = top + (bottom - top) * ratio
                draw.line((left, y, right, y), fill=color(self.theme.field_border), width=scale)
            if len(points) < 2:
                return image
            end = points[-1][0]
            coordinates = [
                (left + (stamp - end + self.history.duration) / self.history.duration * (right - left),
                 bottom - (sample / ceiling) * (bottom - top))
                for stamp, sample in ((point[0], point[self.series]) for point in points)
            ]
            curve = [coordinates[0]]
            # Interpolate between measured samples without introducing false peaks.
            for (x1, y1), (x2, y2) in zip(coordinates, coordinates[1:]):
                for fraction in (0.25, 0.5, 0.75, 1.0):
                    ease = fraction * fraction * (3 - 2 * fraction)
                    curve.append((x1 + (x2 - x1) * fraction, y1 + (y2 - y1) * ease))
            line_color = color(self.accent)
            base_color = ImageColor.getrgb(background)
            accent_color = ImageColor.getrgb(line_color)
            fill = tuple(round(base * 0.82 + ink * 0.18) for base, ink in zip(base_color, accent_color))
            draw.polygon([(curve[0][0], bottom), *curve, (curve[-1][0], bottom)], fill=fill)
            draw.line(curve, fill=line_color, width=2 * scale, joint="curve")
            return image

        self._image = self.ctk.CTkImage(light_image=render(0), dark_image=render(1), size=(width, height))
        self.label.configure(image=self._image)
