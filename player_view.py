"""In-application video surface. Tk owns drawing; the engine owns all decoding."""
from __future__ import annotations

from pathlib import Path
import time
import tkinter as tk
from typing import Callable

from PIL import Image, ImageOps, ImageTk

import ui_theme as ui
from fullscreen_controls import FullscreenControls


def clock_label(seconds: float) -> str:
    total = max(0, int(seconds or 0))
    minutes, seconds = divmod(total, 60)
    hours, minutes = divmod(minutes, 60)
    return f"{hours}:{minutes:02}:{seconds:02}" if hours else f"{minutes:02}:{seconds:02}"


class PlayerView(tk.Frame):
    def __init__(self, parent: tk.Misc, *, on_back: Callable[[], None],
                 on_fullscreen: Callable[[], None]):
        super().__init__(parent, bg=ui.BG)
        self.on_back = on_back
        self.on_fullscreen = on_fullscreen
        self.engine = None
        self._retired = []
        self._poll_after = None
        self._click_after = None
        self._resize_after = None
        self._closed = False
        self._fullscreen = False
        self._fullscreen_controls = None
        self._hud_activity_at = 0.
        self._hud_pointer = None
        self._dragging = False
        self._seek_value = 0.0
        self._volume = .65
        self._muted = False
        self._state = None
        self._photo = None
        self._last_image = None
        self._render_key = None
        self._last_state_at = 0.0
        self._button_state = None
        self.frames_displayed = 0
        self.video_rect = (0, 0, 0, 0)
        self.title_var = tk.StringVar(self, "播放视频")
        self.time_var = tk.StringVar(self, "0:00 / 0:00")
        self.state_var = tk.StringVar(self, "正在打开视频…")
        self._build()
        self.bind("<Destroy>", lambda event: self.close() if event.widget is self else None, add="+")

    def _build(self):
        self.rowconfigure(1, weight=1)
        self.columnconfigure(0, weight=1)
        self.header = tk.Frame(self, bg=ui.BG)
        self.header.grid(row=0, column=0, sticky="ew", padx=24, pady=(18, 14))
        self.header.columnconfigure(1, weight=1)
        ui.Button(self.header, text="返回", icon="chevron_left", variant="ghost",
                  command=self.on_back, height=36).grid(row=0, column=0, padx=(0, 14))
        tk.Label(self.header, textvariable=self.title_var, bg=ui.BG, fg=ui.TEXT,
                 font=ui.font(12, "bold"), anchor="w").grid(row=0, column=1, sticky="ew")
        tk.Label(self.header, text="本地播放", bg=ui.BG, fg=ui.MUTED,
                 font=ui.font(9)).grid(row=0, column=2, padx=(12, 0))
        if not hasattr(self, "screen") or not self.screen.winfo_exists():
            self.viewport = tk.Frame(self, bg="#000000", cursor="hand2")
            self.viewport.grid(row=1, column=0, sticky="nsew", padx=24)
            self.viewport.bind("<Configure>", self._resized)
            self.viewport.bind("<Button-1>", self._screen_click)
            self.viewport.bind("<Double-Button-1>", self._screen_double_click)
            self._native_surface_size = None
            self.screen = tk.Canvas(self.viewport, bg="#000000", highlightthickness=0,
                                    borderwidth=0, takefocus=True, cursor="hand2")
            self.screen.place(relx=.5, rely=.5, anchor="center", relwidth=1, relheight=1)
            self.screen.bind("<Configure>", self._resized)
            self.screen.bind("<Expose>", self._screen_exposed)
            self.screen.bind("<Button-1>", self._screen_click)
            self.screen.bind("<Double-Button-1>", self._screen_double_click)
            self._image_item = self.screen.create_image(0, 0, anchor="center")
            self._message_item = self.screen.create_text(0, 0, text="正在打开视频…", fill="#D7DBE1",
                                                         font=ui.font(12), justify="center")
        self.controls = tk.Frame(self, bg=ui.BG)
        self.controls.grid(row=2, column=0, sticky="ew", padx=24, pady=(8, 17))
        self.timeline = tk.Canvas(self.controls, bg=ui.BG, height=22,
                                  highlightthickness=0, borderwidth=0, takefocus=True, cursor="hand2")
        self.timeline.pack(fill="x")
        self.timeline.bind("<Configure>", lambda _event: self._paint_timeline())
        self.timeline.bind("<ButtonPress-1>", self._seek_start)
        self.timeline.bind("<B1-Motion>", self._seek_drag)
        self.timeline.bind("<ButtonRelease-1>", self._seek_end)
        row = tk.Frame(self.controls, bg=ui.BG)
        row.pack(fill="x", pady=(5, 0))
        self.play_button = ui.Button(row, icon="pause", text="暂停", width=94, height=38,
                                     variant="primary", command=self.toggle_pause)
        self.play_button.pack(side="left")
        self.time_label = tk.Label(row, textvariable=self.time_var, font=ui.font(10, mono=True),
                                   bg=ui.BG, fg=ui.TEXT)
        self.time_label.pack(side="left", padx=14)
        self.full_button = ui.Button(row, icon="restore" if self._fullscreen else "fullscreen",
                                     text="退出全屏" if self._fullscreen else "全屏", height=38,
                                     variant="ghost", command=self.on_fullscreen)
        self.full_button.pack(side="right", padx=(12, 0))
        self.volume_canvas = tk.Canvas(row, bg=ui.BG, width=88, height=34,
                                       highlightthickness=0, borderwidth=0, cursor="hand2", takefocus=True)
        self.volume_canvas.pack(side="right")
        self.volume_canvas.bind("<Button-1>", self._volume_mouse)
        self.volume_canvas.bind("<B1-Motion>", self._volume_mouse)
        self.mute_button = ui.Button(row, icon="mute" if self._muted else "volume", width=36,
                                     height=36, variant="icon", command=self.toggle_mute)
        self.mute_button.pack(side="right", padx=(6, 0))
        self.state_label = tk.Label(row, textvariable=self.state_var, bg=ui.BG, fg=ui.MUTED,
                                    font=ui.font(9), anchor="w")
        self.state_label.pack(side="left", padx=(6, 0))
        self._paint_volume()
        self._paint_timeline()
        if self._fullscreen:
            self.header.grid_remove()
            self.controls.grid_remove()
            self.viewport.grid_configure(padx=0)

    def open(self, path: Path, *, title: str = ""):
        self.stop()
        self.title_var.set(title or path.stem)
        self.state_var.set("正在打开视频…")
        self.time_var.set("0:00 / 0:00")
        self._last_image = None
        self._photo = None
        self._state = None
        self._render_key = None
        self._button_state = None
        self.frames_displayed = 0
        self.screen.itemconfigure(self._image_item, image="")
        self._show_message("正在打开视频…")
        try:
            from media_engine import PlaybackEngine
            self.engine = PlaybackEngine(Path(path), window_id=self.screen.winfo_id(),
                                         volume=0. if self._muted else self._volume)
            if self._muted:
                self.engine.set_muted(True)
            self._send_output_size()
        except Exception:
            self.state_var.set("无法播放")
            self._show_message("未能启动内置播放器。请使用完整发行包重试。")
        self.screen.focus_set()
        if self._fullscreen:
            self.set_fullscreen(True)
        self._ensure_poll()

    @property
    def alive(self) -> bool:
        return bool((self.engine and self.engine.alive) or any(engine.alive for engine in self._retired))

    def _ensure_poll(self):
        if not self._closed and self._poll_after is None:
            self._poll_after = self.after(16, self._poll)

    def _poll(self):
        self._poll_after = None
        if self._closed:
            return
        self._retired[:] = [engine for engine in self._retired if engine.alive]
        engine = self.engine
        if engine is not None:
            state = engine.snapshot()
            self._state = state
            if getattr(engine, "native", False):
                self._draw_video()
            frame = engine.pop_frame()
            if frame is not None:
                self._last_image = Image.frombytes("RGB", (frame.width, frame.height), frame.pixels)
                self._render_key = None
                self.frames_displayed += 1
                self._draw_video()
            if time.monotonic() - self._last_state_at >= .1:
                self._last_state_at = time.monotonic()
                self._display_state(state)
                self._update_fullscreen_controls(state)
        if engine is not None or self._retired:
            self._ensure_poll()

    def _display_state(self, state):
        playing = state.status == "playing" and not state.paused
        button = (state.status, state.paused)
        if button != self._button_state:
            self._button_state = button
            self.play_button.configure(icon="pause" if playing else "refresh" if state.status == "ended" else "play",
                                       text="暂停" if playing else "重播" if state.status == "ended" else "播放",
                                       state="disabled" if state.status in ("opening", "error", "closed") else "normal")
        status = {"opening": "正在打开…", "playing": "", "paused": "已暂停", "ended": "播放完毕", "error": "无法播放"}
        self.state_var.set(status.get(state.status, ""))
        if state.status == "error":
            self._show_message(state.error or "无法解码这个视频，请尝试其他文件。")
        elif state.status == "opening":
            self._show_message("正在打开视频…")
        else:
            self._show_message("")
        position = self._seek_value if self._dragging else state.position
        self.time_var.set(f"{clock_label(position)} / {clock_label(state.duration)}")
        self._paint_timeline()

    def _draw_video(self):
        width, height = self.screen.winfo_width(), self.screen.winfo_height()
        if self.engine is not None and getattr(self.engine, "native", False) and self._state:
            source_w, source_h = self._state.video_size
            if source_w > 0 and source_h > 0:
                available_w, available_h = self.viewport.winfo_width(), self.viewport.winfo_height()
                ratio = min(available_w / source_w, available_h / source_h)
                shown_w, shown_h = max(1, round(source_w * ratio)), max(1, round(source_h * ratio))
                if (shown_w, shown_h) != self._native_surface_size:
                    self._native_surface_size = shown_w, shown_h
                    self.screen.place_configure(relwidth=0, relheight=0, width=shown_w, height=shown_h)
                self.video_rect = (0, 0, shown_w, shown_h)
            return
        if self._last_image is None or min(width, height) < 2:
            return
        key = (id(self._last_image), width, height)
        if key == self._render_key:
            return
        image = ImageOps.contain(self._last_image, (width, height), Image.Resampling.BILINEAR)
        self._photo = ImageTk.PhotoImage(image, master=self)
        self.screen.itemconfigure(self._image_item, image=self._photo)
        self.screen.coords(self._image_item, width / 2, height / 2)
        self.video_rect = ((width - image.width) // 2, (height - image.height) // 2, image.width, image.height)
        self._render_key = key

    def _show_message(self, value):
        if self.screen.itemcget(self._message_item, "text") == value and not value:
            return
        self.screen.itemconfigure(self._message_item, text=value, width=max(180, self.screen.winfo_width() - 60))
        self.screen.coords(self._message_item, self.screen.winfo_width() / 2, self.screen.winfo_height() / 2)
        self.screen.tag_raise(self._message_item)

    def _screen_exposed(self, _event):
        if self.engine is None or not getattr(self.engine, "native", False):
            return
        if self.engine.snapshot().status not in ("paused", "ended"):
            return
        now = time.monotonic()
        if now - getattr(self, "_last_native_repaint", 0.) >= .2:
            self._last_native_repaint = now
            self.engine.set_output_size(self.screen.winfo_width(), self.screen.winfo_height())

    def _resized(self, _event):
        if self._closed:
            return
        self._draw_video()
        self._show_message(self.screen.itemcget(self._message_item, "text"))
        if self._resize_after is not None:
            self.after_cancel(self._resize_after)
        self._resize_after = self.after(100, self._resize_video)

    def _resize_video(self):
        self._resize_after = None
        self._send_output_size()

    def _send_output_size(self):
        if self.engine is not None:
            self.engine.set_output_size(max(2, self.screen.winfo_width()), max(2, self.screen.winfo_height()))

    def toggle_pause(self):
        self._fullscreen_activity()
        if self.engine is not None:
            state = self.engine.snapshot()
            self.engine.set_paused(not state.paused and state.status != "ended")

    def seek(self, seconds):
        self._fullscreen_activity()
        if self.engine is not None and self.engine.snapshot().duration > 0:
            self.engine.seek(seconds)

    def seek_relative(self, offset):
        if self.engine is not None:
            self.seek(self.engine.snapshot().position + offset)

    def _screen_click(self, _event):
        self.screen.focus_set()
        if self._click_after is not None:
            self.after_cancel(self._click_after)
        def click():
            self._click_after = None
            self.toggle_pause()
        self._click_after = self.after(230, click)
        return "break"

    def _screen_double_click(self, _event):
        if self._click_after is not None:
            self.after_cancel(self._click_after)
            self._click_after = None
        self.on_fullscreen()
        return "break"

    def _paint_timeline(self):
        canvas = self.timeline
        width = max(30, canvas.winfo_width())
        position = self._seek_value if self._dragging else self._state.position if self._state else 0
        duration = self._state.duration if self._state else 0
        ratio = max(0., min(1., position / duration)) if duration > 0 else 0
        end = 8 + (width - 16) * ratio
        canvas.delete("all")
        canvas.create_line(8, 11, width - 8, 11, fill=ui.LINE, width=4)
        canvas.create_line(8, 11, end, 11, fill=ui.emphasis(ui.BG), width=4)
        canvas.create_oval(end - 5, 6, end + 5, 16, fill=ui.emphasis(ui.BG), outline="")

    def _seek_start(self, event):
        if not self._state or self._state.duration <= 0:
            return "break"
        self._dragging = True
        self.timeline.focus_set()
        self._seek_drag(event)
        return "break"

    def _seek_drag(self, event):
        if self._dragging and self._state:
            fraction = max(0., min(1., (event.x - 8) / max(1, self.timeline.winfo_width() - 16)))
            self._seek_value = fraction * self._state.duration
            self.time_var.set(f"{clock_label(self._seek_value)} / {clock_label(self._state.duration)}")
            self._paint_timeline()
        return "break"

    def _seek_end(self, event):
        if self._dragging:
            self._seek_drag(event)
            self._dragging = False
            self.seek(self._seek_value)
        return "break"

    def set_volume(self, volume):
        self._fullscreen_activity()
        self._volume = max(0., min(1., float(volume)))
        self._muted = False
        if self.engine is not None:
            self.engine.set_muted(False)
            self.engine.set_volume(self._volume)
        self._paint_volume()

    def _volume_mouse(self, event):
        self.set_volume((event.x - 7) / 74)
        return "break"

    def toggle_mute(self):
        self._fullscreen_activity()
        self._muted = not self._muted
        if self.engine is not None:
            self.engine.set_muted(self._muted)
            if not self._muted:
                self.engine.set_volume(self._volume)
        self._paint_volume()

    def _paint_volume(self):
        self.mute_button.configure(icon="mute" if self._muted or self._volume == 0 else "volume")
        self.volume_canvas.delete("all")
        self.volume_canvas.create_line(7, 17, 81, 17, fill=ui.LINE, width=4)
        end = 7 + (0 if self._muted else self._volume) * 74
        self.volume_canvas.create_line(7, 17, end, 17, fill=ui.emphasis(ui.BG), width=4)
        self.volume_canvas.create_oval(end - 4, 13, end + 4, 21, fill=ui.emphasis(ui.BG), outline="")

    def _fullscreen_activity(self):
        self._hud_activity_at = time.monotonic()
        if self._fullscreen and self._fullscreen_controls is not None:
            self.screen.configure(cursor="hand2")
            self.viewport.configure(cursor="hand2")
            self._fullscreen_controls.show()

    def _update_fullscreen_controls(self, state):
        overlay = self._fullscreen_controls
        if not self._fullscreen or overlay is None:
            return
        if not self.winfo_viewable():
            overlay.hide()
            return
        overlay.follow_video()
        pointer = self.winfo_pointerxy()
        moved = pointer != self._hud_pointer
        self._hud_pointer = pointer
        left, top = self.viewport.winfo_rootx(), self.viewport.winfo_rooty()
        within_video = left <= pointer[0] < left + self.viewport.winfo_width() and top <= pointer[1] < top + self.viewport.winfo_height()
        if moved and within_video:
            self._fullscreen_activity()
        overlay.update_playback(state)
        if state.status != "playing" or state.paused:
            overlay.show()
            self.screen.configure(cursor="hand2")
            self.viewport.configure(cursor="hand2")
        elif (time.monotonic() - self._hud_activity_at >= 2.2 and not overlay.interacting
              and not overlay.pointer_inside(*pointer)):
            overlay.hide()
            self.screen.configure(cursor="none")
            self.viewport.configure(cursor="none")

    def set_fullscreen(self, enabled):
        self._fullscreen = bool(enabled)
        if enabled:
            self.header.grid_remove()
            self.controls.grid_remove()
            if self._fullscreen_controls is None:
                self._fullscreen_controls = FullscreenControls(self)
            self._hud_pointer = self.winfo_pointerxy()
        else:
            if self._fullscreen_controls is not None:
                self._fullscreen_controls.destroy()
                self._fullscreen_controls = None
            self.header.grid()
            self.controls.grid()
            self.screen.configure(cursor="hand2")
            self.viewport.configure(cursor="hand2")
        self.viewport.grid_configure(padx=0 if enabled else 24)
        self.full_button.configure(text="退出全屏" if enabled else "全屏", icon="restore" if enabled else "fullscreen")
        self.screen.focus_set()
        self._fullscreen_activity()

    def apply_theme(self):
        for token in (self._click_after, self._resize_after):
            if token is not None:
                self.after_cancel(token)
        self._click_after = self._resize_after = None
        for child in self.winfo_children():
            if child is not self.viewport:
                child.destroy()
        self.configure(bg=ui.BG)
        self._button_state = None
        self._render_key = None
        self._build()
        self._draw_video()
        if self._state is not None:
            self._display_state(self._state)

    def stop(self):
        if self._fullscreen_controls is not None:
            self._fullscreen_controls.destroy()
            self._fullscreen_controls = None
        if self.screen.winfo_exists():
            self.screen.configure(cursor="hand2")
            self.viewport.configure(cursor="hand2")
        for name in ("_poll_after", "_click_after", "_resize_after"):
            token = getattr(self, name)
            if token is not None:
                self.after_cancel(token)
                setattr(self, name, None)
        if self.engine is not None:
            self.engine.close()
            self._retired.append(self.engine)
            self.engine = None
        self._retired[:] = [engine for engine in self._retired if engine.alive]
        if self._retired:
            self._ensure_poll()

    def close(self):
        if not self._closed:
            self._closed = True
            self.stop()
