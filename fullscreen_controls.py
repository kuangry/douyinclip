"""Translucent fullscreen controls above the native video renderer."""
from __future__ import annotations

import os
import tkinter as tk

import ui_theme as ui


class FullscreenControls(tk.Toplevel):
    HEIGHT = 92
    BACKGROUND = "#11161D"
    OPACITY = .76

    def __init__(self, player):
        self.player = player
        self.owner = player.winfo_toplevel()
        super().__init__(self.owner, bg=self.BACKGROUND)
        self.withdraw()
        self.overrideredirect(True)
        self.transient(self.owner)
        self.attributes("-alpha", self.OPACITY)
        self.attributes("-topmost", self.owner.attributes("-topmost"))
        self.canvas = tk.Canvas(self, bg=self.BACKGROUND, highlightthickness=0,
                                borderwidth=0, height=self.HEIGHT, takefocus=False)
        self.canvas.pack(fill="both", expand=True)
        self._geometry = None
        self._state = None
        self._images = {name: ui.icon_photo(self, name, 20, "#F5F7FA")
                        for name in ("play", "pause", "refresh", "volume", "mute", "restore")}
        self._regions = {}
        self._hover = None
        self._pressed = None
        self._drag = None
        self._seek_preview = 0.
        self.canvas.bind("<Motion>", self._motion)
        self.canvas.bind("<Leave>", self._leave)
        self.canvas.bind("<ButtonPress-1>", self._press)
        self.canvas.bind("<B1-Motion>", self._motion)
        self.canvas.bind("<ButtonRelease-1>", self._release)
        self.canvas.bind("<Configure>", lambda _event: self._paint())

    @property
    def interacting(self):
        return self._drag is not None or self._pressed is not None

    def update_playback(self, state):
        self._state = state
        self._paint()

    def follow_video(self):
        screen = self.player.viewport
        width = max(1, min(1400, screen.winfo_width() - 48))
        x = screen.winfo_rootx() + (screen.winfo_width() - width) // 2
        y = screen.winfo_rooty() + screen.winfo_height() - self.HEIGHT - 18
        geometry = (x, y, width)
        if geometry != self._geometry:
            self._geometry = geometry
            self.geometry(f"{width}x{self.HEIGHT}{x:+d}{y:+d}")
            self.update_idletasks()
            self._style_native(width)

    def show(self):
        self.follow_video()
        if not self.winfo_ismapped():
            self.deiconify()
        self.lift(self.owner)

    def hide(self):
        self.withdraw()
        self._hover = None
        self._pressed = None

    def pointer_inside(self, x, y):
        if not self.winfo_ismapped():
            return False
        return (self.winfo_rootx() <= x < self.winfo_rootx() + self.winfo_width()
                and self.winfo_rooty() <= y < self.winfo_rooty() + self.winfo_height())

    def _paint(self):
        if not self.winfo_exists():
            return
        width = max(320, self.winfo_width())
        canvas = self.canvas
        canvas.delete("all")
        state = self._state
        ratio = self._seek_preview if self._drag == "seek" else (
            state.position / state.duration if state and state.duration > 0 else 0.)
        end = 24 + (width - 48) * max(0., min(1., ratio))
        canvas.create_line(24, 20, width - 24, 20, fill="#626975", width=3)
        canvas.create_line(24, 20, end, 20, fill="#F5F7FA", width=3)
        canvas.create_oval(end - 4, 16, end + 4, 24, fill="#FFFFFF", outline="")
        volume_start, volume_end = width - 232, width - 152
        self._regions = {"seek": (16, 5, width - 16, 34), "play": (16, 40, 60, 82),
                         "mute": (width - 285, 40, width - 242, 82),
                         "volume": (volume_start - 7, 40, volume_end + 7, 82),
                         "fullscreen": (width - 124, 40, width - 12, 82)}
        if self._hover in ("play", "mute", "fullscreen"):
            canvas.create_rectangle(*self._regions[self._hover], fill="#313943", outline="")
        playing = state and state.status == "playing" and not state.paused
        icon = "pause" if playing else "refresh" if state and state.status == "ended" else "play"
        canvas.create_image(38, 61, image=self._images[icon])
        label = self.player.time_var.get()
        canvas.create_text(76, 61, text=label, fill="#F5F7FA", font=ui.font(10, mono=True), anchor="w")
        if self.player.state_var.get():
            canvas.create_text(244, 61, text=self.player.state_var.get(), fill="#D6DAE0",
                               font=ui.font(9), anchor="w")
        muted = self.player._muted or self.player._volume <= 0
        canvas.create_image(width - 264, 61, image=self._images["mute" if muted else "volume"])
        canvas.create_line(volume_start, 61, volume_end, 61, fill="#626975", width=3)
        volume = 0. if muted else self.player._volume
        position = volume_start + (volume_end - volume_start) * volume
        canvas.create_line(volume_start, 61, position, 61, fill="#F5F7FA", width=3)
        canvas.create_oval(position - 3, 58, position + 3, 64, fill="#F5F7FA", outline="")
        canvas.create_image(width - 103, 61, image=self._images["restore"])
        canvas.create_text(width - 85, 61, text="退出全屏", fill="#F5F7FA", font=ui.font(10), anchor="w")

    def _hit(self, event):
        for name, (left, top, right, bottom) in self._regions.items():
            if left <= event.x <= right and top <= event.y <= bottom:
                return name
        return None

    def _motion(self, event):
        self.player._fullscreen_activity()
        self._hover = self._hit(event)
        if self._drag == "seek":
            self._seek_preview = max(0., min(1., (event.x - 24) / max(1, self.winfo_width() - 48)))
        elif self._drag == "volume":
            self.player.set_volume((event.x - self.winfo_width() + 232) / 80)
        self.canvas.configure(cursor="hand2" if self._hover or self._drag else "arrow")
        self._paint()
        return "break"

    def _leave(self, _event):
        self._hover = None
        self._paint()

    def _press(self, event):
        self.player._fullscreen_activity()
        self.player.screen.focus_set()
        self._pressed = self._hit(event)
        if self._pressed == "seek" and self._state and self._state.duration > 0:
            self._drag = "seek"
        elif self._pressed == "volume":
            self._drag = "volume"
        self._motion(event)
        return "break"

    def _release(self, event):
        pressed, drag = self._pressed, self._drag
        self._motion(event)
        self._drag = self._pressed = None
        if drag == "seek" and self._state:
            self.player.seek(self._seek_preview * self._state.duration)
        elif pressed == self._hit(event):
            if pressed == "play":
                self.player.toggle_pause()
            elif pressed == "mute":
                self.player.toggle_mute()
            elif pressed == "fullscreen":
                self.player.on_fullscreen()
                return "break"
        self._paint()
        return "break"

    def _style_native(self, width):
        if os.name != "nt":
            return
        import ctypes as C
        from ctypes import wintypes as W
        user = C.WinDLL("user32")
        gdi = C.WinDLL("gdi32")
        user.GetAncestor.argtypes = [W.HWND, W.UINT]
        user.GetAncestor.restype = W.HWND
        get_style = user.GetWindowLongPtrW if C.sizeof(C.c_void_p) == 8 else user.GetWindowLongW
        set_style = user.SetWindowLongPtrW if C.sizeof(C.c_void_p) == 8 else user.SetWindowLongW
        get_style.argtypes = [W.HWND, C.c_int]
        get_style.restype = C.c_ssize_t
        set_style.argtypes = [W.HWND, C.c_int, C.c_ssize_t]
        set_style.restype = C.c_ssize_t
        hwnd = user.GetAncestor(self.winfo_id(), 2)
        # Keep keyboard focus with the player, and omit the floating controls from Alt+Tab.
        set_style(hwnd, -20, get_style(hwnd, -20) | 0x08000080)
        gdi.CreateRoundRectRgn.argtypes = [C.c_int] * 6
        gdi.CreateRoundRectRgn.restype = W.HANDLE
        user.SetWindowRgn.argtypes = [W.HWND, W.HANDLE, W.BOOL]
        user.SetWindowRgn.restype = C.c_int
        gdi.DeleteObject.argtypes = [W.HANDLE]
        region = gdi.CreateRoundRectRgn(0, 0, width + 1, self.HEIGHT + 1, 24, 24)
        if region and not user.SetWindowRgn(hwnd, region, True):
            gdi.DeleteObject(region)
