"""Theme-aware desktop controls shared by the ten visual styles."""
from __future__ import annotations

from dataclasses import dataclass
from functools import lru_cache
import math
import os
import tkinter as tk
from tkinter import font as tkfont
from typing import Callable

from PIL import Image, ImageColor, ImageDraw, ImageTk

from themes import ThemeSpec, get_theme as find_theme, render_motif

_theme = find_theme()
VERSION = "1.4.1"


def get_theme() -> ThemeSpec:
    return _theme


def set_theme(theme_id: str | None = None) -> ThemeSpec:
    """Select semantic style values before constructing or refreshing widgets."""
    global _theme
    _theme = find_theme(theme_id)
    for key in ("bg", "sidebar", "surface", "field", "hover", "text", "secondary", "muted",
                "accent", "accent_hover", "accent_text", "line", "select", "error", "success",
                "font", "title_font", "mono_font"):
        globals()[key.upper()] = getattr(_theme, key)
    if "icon_image" in globals():
        icon_image.cache_clear()
        rounded_image.cache_clear()
    return _theme


set_theme()


def font(size: int = 10, weight: str = "normal", *, title: bool = False, mono: bool = False) -> tuple:
    return (TITLE_FONT if title else MONO_FONT if mono else FONT), size, weight


def blend(first: str, second: str, amount: float) -> str:
    a, b = ImageColor.getrgb(first), ImageColor.getrgb(second)
    return "#" + "".join(f"{round(x * (1 - amount) + y * amount):02x}" for x, y in zip(a, b))


def emphasis(background: str | None = None) -> str:
    def light(value):
        rgb = ImageColor.getrgb(value)
        linear = [channel / 255 / 12.92 if channel / 255 <= .04045 else
                  ((channel / 255 + .055) / 1.055) ** 2.4 for channel in rgb]
        return sum(channel * weight for channel, weight in zip(linear, (.2126, .7152, .0722)))
    backdrop = light(background or BG)
    for color in (ACCENT, TEXT):
        low, high = sorted((light(color), backdrop))
        if (high + .05) / (low + .05) >= 4.5:
            return color
    return "#FFFFFF" if backdrop < .18 else "#171717"


def parent_color(parent: tk.Misc) -> str:
    try:
        value = str(parent.cget("background"))
        # Tk accepts system colour names which Pillow cannot resolve.
        red, green, blue = parent.winfo_rgb(value)
        return f"#{red // 257:02x}{green // 257:02x}{blue // 257:02x}"
    except tk.TclError:
        return BG


@lru_cache(maxsize=32)
def rounded_image(width: int, height: int, radius: int, fill: str, background: str,
                  outline: str | None = None, *, border_width: int = 1, shadow: int = 0) -> Image.Image:
    scale = 3
    width, height = max(1, width), max(1, height)
    image = Image.new("RGB", (width * scale, height * scale), background)
    draw = ImageDraw.Draw(image)
    offset = min(max(0, shadow), width - 1, height - 1) * scale
    if offset:
        shadow_ink = TEXT if get_theme().kind in ("brutal", "pixel") else blend(BG, TEXT, .13)
        draw.rounded_rectangle((offset, offset, width * scale - 1, height * scale - 1),
                               radius=radius * scale, fill=shadow_ink)
    bounds = (0, 0, width * scale - 1 - offset, height * scale - 1 - offset)
    draw.rounded_rectangle(bounds, radius=radius * scale, fill=fill,
                           outline=outline, width=max(1, border_width * scale))
    if get_theme().kind in ("glass", "chrome") and fill in (SURFACE, FIELD, SIDEBAR) and min(width, height) > 2 * (border_width + shadow) + 1:
        mask = Image.new("L", image.size)
        inset = max(1, border_width * scale) if outline else 0
        ImageDraw.Draw(mask).rounded_rectangle((inset, inset, bounds[2] - inset, bounds[3] - inset),
                                               radius=max(0, radius * scale - inset), fill=255)
        gradient = Image.new("RGB", image.size)
        painter = ImageDraw.Draw(gradient)
        for y in range(height * scale):
            amount = .12 * (1 - y / max(1, height * scale - 1))
            painter.line((0, y, width * scale, y), fill=blend(fill, "#ffffff", amount))
        image.paste(gradient, (0, 0), mask)
    return image.resize((width, height), Image.Resampling.LANCZOS)


@lru_cache(maxsize=256)
def icon_image(name: str, size: int = 20, color: str | None = None) -> Image.Image:
    color = color or SECONDARY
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
    elif name == "pause":
        box((6, 4, 10, 20), 1, fill=color)
        box((14, 4, 18, 20), 1, fill=color)
    elif name == "chevron_left":
        line([(15, 6), (9, 12), (15, 18)])
    elif name in ("fullscreen", "restore"):
        for values in ([(9, 3), (3, 3), (3, 9)], [(15, 3), (21, 3), (21, 9)],
                       [(3, 15), (3, 21), (9, 21)], [(15, 21), (21, 21), (21, 15)]):
            line(values)
        if name == "restore":
            box((8, 8, 16, 16), 1)
    elif name in ("volume", "mute"):
        line([(3, 9), (7, 9), (12, 5), (12, 19), (7, 15), (3, 15), (3, 9)])
        if name == "volume":
            draw.arc(tuple(round(value * unit) for value in (7, 3, 22, 21)), -55, 55, fill=color, width=stroke)
            draw.arc(tuple(round(value * unit) for value in (9, 7, 18, 17)), -55, 55, fill=color, width=stroke)
        else:
            line([(16, 9), (21, 15)])
            line([(16, 15), (21, 9)])
    elif name == "check":
        line([(5, 12), (10, 17), (20, 6)])
    elif name == "more":
        for x in (5, 12, 19):
            ellipse((x - 1.1, 11, x + 1.1, 13.2), fill=color)
    elif name in ("collection", "film"):
        box((5, 6, 21, 21), 2)
        line([(3, 17), (3, 3), (17, 3)])
        draw.polygon(points([(11, 10), (16, 13.5), (11, 17)]), fill=color)
    elif name == "palette":
        ellipse((3, 3, 21, 21))
        for x, y in ((8, 8), (14, 7), (17, 12), (8, 15)):
            ellipse((x - 1.2, y - 1.2, x + 1.2, y + 1.2), fill=color)
    elif name == "logo":
        box((1, 1, 23, 23), 7, fill=color)
        ink = ACCENT_TEXT
        draw.polygon(points([(8, 6.5), (17, 12), (8, 17.5)]), fill=ink)
        draw.line(points([(18.5, 7), (18.5, 17)]), fill=ink, width=stroke)
    else:
        ellipse((5, 5, 19, 19))
    return image.resize((size, size), Image.Resampling.LANCZOS)


def icon_photo(master: tk.Misc, name: str, size: int = 20, color: str | None = None) -> ImageTk.PhotoImage:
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
            fill, ink, outline = ACCENT, ACCENT_TEXT, None
            if self._hover:
                fill = ACCENT_HOVER
        elif variant == "nav":
            fill, ink, outline = (SELECT, emphasis(SELECT), None) if self._selected else (self._background, SECONDARY, None)
        elif variant == "chip":
            fill, ink, outline = (SELECT, emphasis(SELECT), None) if self._selected else (self._background, SECONDARY, None)
        elif variant in ("ghost", "icon"):
            fill, ink, outline = self._background, SECONDARY, None
        if self._hover and variant != "primary":
            fill = HOVER if not self._selected else SELECT
            ink = TEXT if not self._selected else emphasis(SELECT)
        if self._pressed:
            fill = SELECT if variant != "primary" else blend(ACCENT, TEXT, .13)
        if self._state == "disabled":
            fill, ink, outline = SURFACE, MUTED, None
        if self._focus and self._state != "disabled":
            outline = emphasis(fill)
        ink = self._foreground or ink
        self.delete("all")
        self._image = ImageTk.PhotoImage(rounded_image(max(1, width), height, get_theme().button_radius, fill,
                                                     self._background, outline,
                                                     border_width=get_theme().border_width,
                                                     shadow=get_theme().shadow if variant in ("primary", "secondary") else 0), master=self)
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
    def __init__(self, parent: tk.Misc, *, background: str | None = None, fill: str | None = None,
                 radius: int | None = None, padding: int = 20):
        super().__init__(parent, bg=background or parent_color(parent), borderwidth=0, highlightthickness=0)
        fill = fill or SURFACE
        self._fill = fill
        self._radius = get_theme().radius if radius is None else radius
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
                                                     self._fill, self.cget("bg"), LINE,
                                                     border_width=get_theme().border_width,
                                                     shadow=get_theme().shadow), master=self)
        self._canvas.delete("all")
        self._canvas.create_image(0, 0, image=self._image, anchor="nw")


@dataclass(frozen=True)
class MenuItem:
    label: str
    command: Callable[[], None]
    icon: str | None = None
    checked: bool = False
    enabled: bool = True


class PopupMenu(tk.Toplevel):
    """A single transient menu with native rounded clipping on Windows."""
    def __init__(self, parent: tk.Misc, items: list[MenuItem | None], *, width: int = 208):
        self._owner = parent.winfo_toplevel()
        previous = getattr(self._owner, "_theme_popup", None)
        if previous is not None:
            previous.close(restore_focus=False)
        super().__init__(self._owner, bg=SURFACE, borderwidth=0, highlightthickness=0)
        self.withdraw()
        self.overrideredirect(True)
        self.transient(self._owner)
        self.attributes("-topmost", self._owner.attributes("-topmost"))
        self.items = list(items)
        self._closed = False
        self._anchor: tk.Misc | None = None
        self._bindings: list[tuple[tk.Misc, str, str]] = []
        self._focus_after = None
        self._previous_grab = None
        self._pressed = -1
        self._active = next((i for i, item in enumerate(items) if item and item.enabled and item.checked),
                            next((i for i, item in enumerate(items) if item and item.enabled), -1))
        measure = tkfont.Font(self, font=font(10)).measure
        self._width = max(width, max((measure(item.label) + 86 for item in items if item), default=width))
        self._rows: list[tuple[int, int, int]] = []
        y = 8
        for index, item in enumerate(items):
            self._rows.append((index, y, y + (9 if item is None else 38)))
            y = self._rows[-1][2]
        self._height = y + 8
        self.canvas = tk.Canvas(self, bg=SURFACE, width=self._width, height=self._height,
                                borderwidth=0, highlightthickness=0, takefocus=True)
        self.canvas.pack()
        self._images = []
        self.bind("<Motion>", self._motion)
        self.bind("<Leave>", self._leave)
        self.bind("<ButtonPress-1>", self._mouse_down)
        self.bind("<ButtonRelease-1>", self._mouse_up)
        self.bind("<ButtonPress-3>", lambda _event: self.close())
        self.bind("<Escape>", lambda _event: self.close())
        self.bind("<Tab>", lambda _event: self.close())
        self.bind("<Up>", lambda _event: self._step(-1))
        self.bind("<Down>", lambda _event: self._step(1))
        self.bind("<Home>", lambda _event: self._edge(False))
        self.bind("<End>", lambda _event: self._edge(True))
        for sequence in ("<Return>", "<KP_Enter>", "<space>"):
            self.bind(sequence, lambda _event: self._invoke(self._active))
        self.bind("<MouseWheel>", lambda _event: self.close())
        self.bind("<FocusOut>", self._lost_focus)
        self._owner._theme_popup = self
        self._draw()

    def _draw(self):
        if self._closed:
            return
        self.canvas.delete("all")
        self._images.clear()
        background = ImageTk.PhotoImage(rounded_image(self._width, self._height, get_theme().radius,
                                                      SURFACE, BG, LINE,
                                                      border_width=get_theme().border_width), master=self)
        self._images.append(background)
        self.canvas.create_image(0, 0, image=background, anchor="nw")
        for index, top, bottom in self._rows:
            item = self.items[index]
            if item is None:
                self.canvas.create_line(16, top + 4, self._width - 16, top + 4, fill=LINE)
                continue
            active = index == self._active and item.enabled
            ink = emphasis(SELECT if active else SURFACE) if item.checked else TEXT if active else SECONDARY
            if not item.enabled:
                ink = MUTED
            if active:
                highlight = ImageTk.PhotoImage(rounded_image(self._width - 16, 36, min(7, get_theme().button_radius),
                                                             SELECT, SURFACE), master=self)
                self._images.append(highlight)
                self.canvas.create_image(8, top + 1, image=highlight, anchor="nw")
            if item.icon:
                icon = icon_photo(self, item.icon, 17, ink)
                self._images.append(icon)
                self.canvas.create_image(26, (top + bottom) / 2, image=icon)
            self.canvas.create_text(46 if item.icon else 18, (top + bottom) / 2,
                                    text=item.label, anchor="w", fill=ink, font=font(10))
            if item.checked:
                check = icon_photo(self, "check", 15, emphasis(SELECT if active else SURFACE))
                self._images.append(check)
                self.canvas.create_image(self._width - 23, (top + bottom) / 2, image=check)

    def _index_at(self, event) -> int:
        x = event.x_root - self.winfo_rootx()
        y = event.y_root - self.winfo_rooty()
        if not 8 <= x < self._width - 8:
            return -1
        for index, top, bottom in self._rows:
            item = self.items[index]
            if top <= y < bottom and item is not None and item.enabled:
                return index
        return -1

    def _motion(self, event):
        index = self._index_at(event)
        self.canvas.configure(cursor="hand2" if index >= 0 else "arrow")
        if index != self._active:
            self._active = index
            self._draw()

    def _leave(self, _event):
        self._active = -1
        self._draw()

    def _mouse_down(self, event):
        x = event.x_root - self.winfo_rootx()
        y = event.y_root - self.winfo_rooty()
        if not (0 <= x < self._width and 0 <= y < self._height):
            self.close()
            return "break"
        self._pressed = self._index_at(event)
        return "break"

    def _mouse_up(self, event):
        index = self._index_at(event)
        if index >= 0 and index == self._pressed:
            self._invoke(index)
        self._pressed = -1
        return "break"

    def _step(self, delta):
        enabled = [i for i, item in enumerate(self.items) if item and item.enabled]
        if enabled:
            position = enabled.index(self._active) if self._active in enabled else (-1 if delta > 0 else 0)
            self._active = enabled[(position + delta) % len(enabled)]
            self._draw()
        return "break"

    def _edge(self, end):
        enabled = [i for i, item in enumerate(self.items) if item and item.enabled]
        if enabled:
            self._active = enabled[-1 if end else 0]
            self._draw()
        return "break"

    def _invoke(self, index):
        if self._closed or not 0 <= index < len(self.items):
            return "break"
        item = self.items[index]
        if item is not None and item.enabled:
            self.close()
            item.command()
        return "break"

    def _watch(self, widget, sequence, callback):
        token = widget.bind(sequence, callback, add="+")
        self._bindings.append((widget, sequence, token))

    def _owner_configured(self, event):
        if event.widget is self._owner:
            geometry = (self._owner.winfo_rootx(), self._owner.winfo_rooty(),
                        self._owner.winfo_width(), self._owner.winfo_height())
            if geometry != self._owner_geometry:
                self.close()

    def _lost_focus(self, _event):
        if not self._closed and self._focus_after is None:
            self._focus_after = self.after_idle(self._check_focus)

    def _check_focus(self):
        self._focus_after = None
        if not self._closed:
            focused = self.focus_get()
            if focused is None or focused.winfo_toplevel() is not self:
                self.close(restore_focus=False)

    def _work_area(self, x, y):
        fallback = (self.winfo_vrootx(), self.winfo_vrooty(),
                    self.winfo_vrootx() + self.winfo_vrootwidth(),
                    self.winfo_vrooty() + self.winfo_vrootheight())
        if os.name != "nt":
            return fallback
        try:
            import ctypes
            from ctypes import wintypes

            class MonitorInfo(ctypes.Structure):
                _fields_ = [("size", wintypes.DWORD), ("monitor", wintypes.RECT),
                            ("work", wintypes.RECT), ("flags", wintypes.DWORD)]

            user32 = ctypes.WinDLL("user32")
            user32.MonitorFromRect.argtypes = [ctypes.POINTER(wintypes.RECT), wintypes.DWORD]
            user32.MonitorFromRect.restype = wintypes.HANDLE
            user32.GetMonitorInfoW.argtypes = [wintypes.HANDLE, ctypes.POINTER(MonitorInfo)]
            user32.GetMonitorInfoW.restype = wintypes.BOOL
            point = wintypes.RECT(x, y, x + 1, y + 1)
            info = MonitorInfo()
            info.size = ctypes.sizeof(info)
            monitor = user32.MonitorFromRect(ctypes.byref(point), 2)
            if user32.GetMonitorInfoW(monitor, ctypes.byref(info)):
                return info.work.left, info.work.top, info.work.right, info.work.bottom
        except (OSError, AttributeError):
            pass
        return fallback

    def _round_native_frame(self):
        if os.name != "nt":
            return
        import ctypes
        from ctypes import wintypes
        try:
            user32 = ctypes.WinDLL("user32")
            gdi32 = ctypes.WinDLL("gdi32")
            user32.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
            user32.GetAncestor.restype = wintypes.HWND
            user32.SetWindowRgn.argtypes = [wintypes.HWND, wintypes.HANDLE, wintypes.BOOL]
            user32.SetWindowRgn.restype = ctypes.c_int
            gdi32.CreateRoundRectRgn.argtypes = [ctypes.c_int] * 6
            gdi32.CreateRoundRectRgn.restype = wintypes.HANDLE
            gdi32.DeleteObject.argtypes = [wintypes.HANDLE]
            region = gdi32.CreateRoundRectRgn(0, 0, self._width + 1, self._height + 1, get_theme().radius * 2, get_theme().radius * 2)
            if region and not user32.SetWindowRgn(user32.GetAncestor(self.winfo_id(), 2), region, True):
                # A successful SetWindowRgn transfers region ownership to Windows.
                gdi32.DeleteObject(region)
        except (OSError, AttributeError):
            pass

    def show(self, anchor: tk.Misc | None = None, *, x: int | None = None,
             y: int | None = None, align: str = "right"):
        self._anchor = anchor
        if anchor is not None:
            x = anchor.winfo_rootx() + (anchor.winfo_width() - self._width if align == "right" else 0)
            y = anchor.winfo_rooty() + anchor.winfo_height() + 7
        if x is None or y is None:
            raise ValueError("A popup needs an anchor or screen coordinates")
        left, top, right, bottom = self._work_area(x, y)
        if anchor is not None and y + self._height > bottom - 8:
            y = anchor.winfo_rooty() - self._height - 7
        x = max(left + 8, min(x, right - self._width - 8))
        y = max(top + 8, min(y, bottom - self._height - 8))
        self.geometry(f"{self._width}x{self._height}{x:+d}{y:+d}")
        self.update_idletasks()
        self._round_native_frame()
        self.deiconify()
        self.lift()
        self._previous_grab = self.grab_current()
        self.grab_set()
        self.canvas.focus_force()
        self._owner_geometry = (self._owner.winfo_rootx(), self._owner.winfo_rooty(),
                                self._owner.winfo_width(), self._owner.winfo_height())
        self._watch(self._owner, "<Configure>", self._owner_configured)
        self._watch(self._owner, "<Unmap>", lambda event: self.close(restore_focus=False)
                    if event.widget is self._owner else None)
        if anchor is not None:
            self._watch(anchor, "<Destroy>", lambda _event: self.close(restore_focus=False))
        return self

    def close(self, *, restore_focus=True):
        if self._closed:
            return
        self._closed = True
        if self._focus_after is not None:
            self.after_cancel(self._focus_after)
        for widget, sequence, token in self._bindings:
            try:
                widget.unbind(sequence, token)
            except tk.TclError:
                pass
        self._bindings.clear()
        try:
            if self.grab_current() is self:
                self.grab_release()
            if self._previous_grab is not None and self._previous_grab.winfo_exists():
                self._previous_grab.grab_set()
            if restore_focus and self._anchor is not None and self._anchor.winfo_exists():
                self._anchor.focus_set()
        except tk.TclError:
            pass
        if getattr(self._owner, "_theme_popup", None) is self:
            self._owner._theme_popup = None
        self.destroy()


class MotifStrip(tk.Canvas):
    """A restrained material/signature strip, redrawn at the actual widget width."""
    def __init__(self, parent: tk.Misc, *, height: int = 38):
        super().__init__(parent, bg=BG, height=height, highlightthickness=0, borderwidth=0)
        self._height = height
        self._photo = None
        self._last_size = None
        self.bind("<Configure>", self._redraw)

    def _redraw(self, event):
        size = (max(1, event.width), self._height, get_theme().id)
        if size == self._last_size:
            return
        self._last_size = size
        self._photo = ImageTk.PhotoImage(render_motif(get_theme(), size[0], size[1]), master=self)
        self.delete("all")
        self.create_image(0, 0, image=self._photo, anchor="nw")
