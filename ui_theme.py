"""Shared graphite/mint visual language for the desktop interface."""
from __future__ import annotations

from functools import lru_cache
import math
import tkinter as tk
from tkinter import font as tkfont
from typing import Callable

from PIL import Image, ImageDraw, ImageTk

BG = "#101514"
SIDEBAR = "#141B18"
SURFACE = "#19211E"
FIELD = "#111815"
HOVER = "#24312A"
TEXT = "#EFF4F0"
SECONDARY = "#9AA99F"
MUTED = "#6F8075"
ACCENT = "#B7E4C7"
ACCENT_HOVER = "#CDF2D9"
LINE = "#29382F"
SELECT = "#263D30"
ERROR = "#F1A49B"
SUCCESS = "#A7DDB6"
FONT = "Microsoft YaHei UI"
VERSION = "1.2.0"


def font(size: int = 10, weight: str = "normal") -> tuple:
    return FONT, size, weight


def parent_color(parent: tk.Misc) -> str:
    try:
        return str(parent.cget("background"))
    except tk.TclError:
        return BG


@lru_cache(maxsize=32)
def rounded_image(width: int, height: int, radius: int, fill: str, background: str,
                  outline: str | None = None) -> Image.Image:
    scale = 3
    image = Image.new("RGB", (max(1, width) * scale, max(1, height) * scale), background)
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((0, 0, width * scale - 1, height * scale - 1), radius=radius * scale,
                           fill=fill, outline=outline, width=scale if outline else 1)
    return image.resize((max(1, width), max(1, height)), Image.Resampling.LANCZOS)


@lru_cache(maxsize=256)
def icon_image(name: str, size: int = 20, color: str = SECONDARY) -> Image.Image:
    scale = 4
    image = Image.new("RGBA", (size * scale, size * scale))
    draw = ImageDraw.Draw(image)
    unit = size * scale / 24
    stroke = max(1, round(1.65 * unit))

    def points(values):
        return [(round(x * unit), round(y * unit)) for x, y in values]

    def line(values, width=stroke):
        draw.line(points(values), fill=color, width=width, joint="curve")

    def box(values, radius=2, fill=None):
        draw.rounded_rectangle(tuple(round(value * unit) for value in values), radius=round(radius * unit),
                               outline=color if fill is None else None, width=stroke, fill=fill)

    def ellipse(values, fill=None):
        draw.ellipse(tuple(round(value * unit) for value in values), outline=color if fill is None else None,
                     width=stroke, fill=fill)

    if name == "grid":
        for x in (4, 13):
            for y in (4, 13):
                box((x, y, x + 6.5, y + 6.5), radius=1.3)
    elif name in ("star", "star_fill"):
        vertices = []
        for index in range(10):
            angle = -math.pi / 2 + index * math.pi / 5
            radius = 9 if index % 2 == 0 else 4.4
            vertices.append((12 + math.cos(angle) * radius, 12 + math.sin(angle) * radius))
        if name == "star_fill":
            draw.polygon(points(vertices), fill=color)
        else:
            line(vertices + vertices[:1])
    elif name == "download":
        line([(12, 3), (12, 15)])
        line([(7.5, 11), (12, 15.5), (16.5, 11)])
        line([(4, 16), (4, 20), (20, 20), (20, 16)])
    elif name == "folder":
        line([(3, 7), (3, 5), (10, 5), (12, 8), (21, 8), (20, 20), (3, 20), (3, 7), (21, 7)])
    elif name == "search":
        ellipse((4, 3.5, 16.5, 16))
        line([(15.5, 15), (21, 20.5)])
    elif name == "plus":
        line([(12, 5), (12, 19)])
        line([(5, 12), (19, 12)])
    elif name == "refresh":
        draw.arc(tuple(round(value * unit) for value in (4, 4, 20, 20)), 55, 345, fill=color, width=stroke)
        line([(20, 4), (20, 10), (14, 10)])
    elif name in ("chevron_down", "chevron_right"):
        line([(7, 9), (12, 14), (17, 9)] if name.endswith("down") else [(9, 6), (15, 12), (9, 18)])
    elif name in ("arrow_right", "external"):
        if name == "external":
            line([(10, 5), (20, 5), (20, 15)])
            line([(20, 5), (9, 16)])
            line([(5, 8), (5, 20), (17, 20), (17, 17)])
        else:
            line([(4, 12), (20, 12)])
            line([(14, 6), (20, 12), (14, 18)])
    elif name == "link":
        draw.arc(tuple(round(value * unit) for value in (10, 3, 22, 15)), 190, 470, fill=color, width=stroke)
        draw.arc(tuple(round(value * unit) for value in (2, 9, 14, 21)), 10, 290, fill=color, width=stroke)
        line([(8, 16), (16, 8)])
    elif name == "clipboard":
        box((5, 5, 19, 21), 2)
        box((8, 3, 16, 7), 1.5, fill=color)
        line([(9, 12), (15, 12)])
        line([(9, 16), (14, 16)])
    elif name == "close":
        line([(6, 6), (18, 18)])
        line([(6, 18), (18, 6)])
    elif name == "play":
        draw.polygon(points([(9, 5), (20, 12), (9, 19)]), fill=color)
    elif name == "check":
        line([(5, 12), (10, 17), (20, 6)])
    elif name == "more":
        for x in (5, 12, 19):
            ellipse((x - 1.1, 11, x + 1.1, 13.2), fill=color)
    elif name in ("collection", "film"):
        box((5, 6, 21, 21), 2)
        line([(3, 17), (3, 3), (17, 3)])
        draw.polygon(points([(11, 10), (16, 13.5), (11, 17)]), fill=color)
    elif name == "logo":
        box((1, 1, 23, 23), 7, fill=color)
        ink = BG
        draw.polygon(points([(8, 6.5), (17, 12), (8, 17.5)]), fill=ink)
        draw.line(points([(18.5, 7), (18.5, 17)]), fill=ink, width=stroke)
    else:
        ellipse((5, 5, 19, 19))
    return image.resize((size, size), Image.Resampling.LANCZOS)


def icon_photo(master: tk.Misc, name: str, size: int = 20, color: str = SECONDARY) -> ImageTk.PhotoImage:
    return ImageTk.PhotoImage(icon_image(name, size, color), master=master)


class Button(tk.Canvas):
    """A keyboard-accessible rounded button with consistent hit targets."""
    def __init__(self, parent: tk.Misc, *, text: str = "", command: Callable | None = None,
                 variant: str = "secondary", icon: str | None = None, width: int | None = None,
                 height: int = 40, selected: bool = False, background: str | None = None):
        self._text = text
        self._command = command
        self._variant = variant
        self._icon = icon
        self._fixed_width = width
        self._height = height
        self._selected = selected
        self._state = "normal"
        self._hover = False
        self._focus = False
        self._pressed = False
        self._background = background or parent_color(parent)
        self._foreground: str | None = None
        self._font = font(10)
        self._image = None
        self._icon_ref = None
        super().__init__(parent, background=self._background, borderwidth=0, highlightthickness=0,
                         height=height, width=width or 40, cursor="hand2", takefocus=1)
        self._measure()
        self.bind("<Configure>", lambda _event: self._draw())
        self.bind("<Enter>", lambda _event: self._interaction(hover=True))
        self.bind("<Leave>", lambda _event: self._interaction(hover=False, pressed=False))
        self.bind("<FocusIn>", lambda _event: self._interaction(focus=True))
        self.bind("<FocusOut>", lambda _event: self._interaction(focus=False))
        self.bind("<ButtonPress-1>", self._press)
        self.bind("<ButtonRelease-1>", self._release)
        self.bind("<Return>", lambda _event: self.invoke())
        self.bind("<space>", lambda _event: self.invoke())
        self._draw()

    def _measure(self):
        measured = tkfont.Font(self, font=self._font).measure(self._text)
        width = self._fixed_width or (measured + (30 if self._icon else 0) + 30 if self._text else self._height)
        super().configure(width=width, height=self._height)

    def _interaction(self, **values):
        for key, value in values.items():
            setattr(self, "_" + key, value)
        self._draw()

    def _press(self, _event):
        if self._state != "disabled":
            self.focus_set()
            self._interaction(pressed=True)

    def _release(self, event):
        pressed = self._pressed
        self._interaction(pressed=False)
        if pressed and 0 <= event.x < self.winfo_width() and 0 <= event.y < self.winfo_height():
            self.invoke()

    def _draw(self):
        width = self.winfo_width() if self.winfo_width() > 2 else int(super().cget("width"))
        height = self._height
        variant = self._variant
        fill, ink, outline = SURFACE, TEXT, LINE
        if variant == "primary":
            fill, ink, outline = ACCENT, BG, None
            if self._hover:
                fill = ACCENT_HOVER
        elif variant == "nav":
            fill, ink, outline = (SELECT, ACCENT, None) if self._selected else (self._background, SECONDARY, None)
        elif variant == "chip":
            fill, ink, outline = (SELECT, ACCENT, None) if self._selected else (self._background, SECONDARY, None)
        elif variant in ("ghost", "icon"):
            fill, ink, outline = self._background, SECONDARY, None
        if self._hover and variant != "primary":
            fill = HOVER if not self._selected else SELECT
            ink = TEXT if not self._selected else ACCENT
        if self._pressed:
            fill = SELECT if variant != "primary" else "#9ACDAA"
        if self._state == "disabled":
            fill, ink, outline = SURFACE, MUTED, None
        if self._focus and self._state != "disabled":
            outline = ACCENT
        ink = self._foreground or ink
        self.delete("all")
        self._image = ImageTk.PhotoImage(rounded_image(max(1, width), height, 9, fill,
                                                     self._background, outline), master=self)
        self.create_image(0, 0, image=self._image, anchor="nw")
        text_width = tkfont.Font(self, font=self._font).measure(self._text)
        total = text_width + (27 if self._icon and self._text else 20 if self._icon else 0)
        x = 16 if variant == "nav" else (width - total) / 2
        if self._icon:
            self._icon_ref = icon_photo(self, self._icon, 18, ink)
            self.create_image(x + 9, height / 2, image=self._icon_ref)
            x += 27 if self._text else 0
        if self._text:
            self.create_text(x, height / 2, text=self._text, fill=ink, font=self._font, anchor="w")

    def configure(self, cnf=None, **kwargs):
        if cnf is None and not kwargs:
            return super().configure()
        values = dict(cnf or {})
        values.update(kwargs)
        for key, attribute in (("text", "_text"), ("command", "_command"), ("variant", "_variant"),
                               ("icon", "_icon"), ("selected", "_selected"), ("font", "_font"),
                               ("state", "_state"), ("foreground", "_foreground"), ("fg", "_foreground")):
            if key in values:
                setattr(self, attribute, values.pop(key))
        if "width" in values:
            self._fixed_width = values.pop("width")
        if "height" in values:
            self._height = values.pop("height")
        for key in ("bg", "background"):
            if key in values:
                self._background = values[key]
        if values:
            super().configure(**values)
        super().configure(cursor="arrow" if self._state == "disabled" else "hand2")
        self._measure()
        self._draw()

    config = configure

    def cget(self, key):
        if key in ("text", "command", "state", "selected", "variant", "icon"):
            return getattr(self, "_" + key)
        return super().cget(key)

    def set_selected(self, selected: bool):
        self._selected = selected
        self._draw()

    def invoke(self):
        if self._state != "disabled" and self._command is not None:
            return self._command()
        return None


class Panel(tk.Frame):
    def __init__(self, parent: tk.Misc, *, background: str | None = None, fill: str = SURFACE,
                 radius: int = 14, padding: int = 20):
        super().__init__(parent, bg=background or parent_color(parent), borderwidth=0, highlightthickness=0)
        self._fill = fill
        self._radius = radius
        self._image = None
        self._canvas = tk.Canvas(self, bg=self.cget("bg"), highlightthickness=0, borderwidth=0)
        self._canvas.place(x=0, y=0, relwidth=1, relheight=1)
        self.body = tk.Frame(self, bg=fill, borderwidth=0, highlightthickness=0)
        self.body.pack(fill="both", expand=True, padx=padding, pady=padding)
        self.bind("<Configure>", self._resized, add="+")

    def _resized(self, event):
        if event.widget is not self:
            return
        self._image = ImageTk.PhotoImage(rounded_image(max(1, event.width), max(1, event.height), self._radius,
                                                     self._fill, self.cget("bg")), master=self)
        self._canvas.delete("all")
        self._canvas.create_image(0, 0, image=self._image, anchor="nw")
