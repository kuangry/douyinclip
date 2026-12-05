"""Theme gallery with offline previews, explicit apply and keyboard navigation."""
from __future__ import annotations

import tkinter as tk
from typing import Callable

from PIL import Image, ImageDraw, ImageTk

import ui_theme as ui
from themes import CATALOG, get_theme, render_preview


class ThemePicker(tk.Toplevel):
    def __init__(self, parent: tk.Misc, *, current: str, on_apply: Callable[[str], None]):
        super().__init__(parent, bg=ui.BG)
        self.withdraw()
        self.title("主题风格 · DouyinClip")
        self.transient(parent)
        self.attributes("-topmost", parent.attributes("-topmost"))
        self.resizable(False, False)
        self._owner = parent
        self._on_apply = on_apply
        self._selected_id = get_theme(current).id
        self._current = self._selected_id
        self._closed = False
        self._tiles = {}
        self._photos = {}
        self._previous_grab = None
        available = max(640, min(900, self.winfo_screenwidth() - 60))
        self._columns = 5 if available >= 820 else 4
        self._tile_width = (available - 48 - (self._columns - 1) * 12) // self._columns
        self._tile_height = 148

        header = tk.Frame(self, bg=ui.BG)
        header.pack(fill="x", padx=24, pady=(22, 18))
        tk.Label(header, text="主题风格", bg=ui.BG, fg=ui.TEXT,
                 font=ui.font(18, "bold", title=True)).pack(anchor="w")
        tk.Label(header, text="十种不同的气质，选择喜欢的一种。", bg=ui.BG, fg=ui.SECONDARY,
                 font=ui.font(10)).pack(anchor="w", pady=(7, 0))

        grid = tk.Frame(self, bg=ui.BG)
        grid.pack(padx=24, fill="x")
        for index, theme in enumerate(CATALOG):
            tile = tk.Canvas(grid, width=self._tile_width, height=self._tile_height,
                             bg=ui.BG, highlightthickness=0, borderwidth=0, cursor="hand2", takefocus=True)
            tile.grid(row=index // self._columns, column=index % self._columns, sticky="nsew",
                      padx=(0, 12 if index % self._columns < self._columns - 1 else 0), pady=(0, 12))
            self._tiles[theme.id] = tile
            tile.bind("<Button-1>", lambda _event, theme_id=theme.id: self.select(theme_id))
            tile.bind("<FocusIn>", lambda _event, theme_id=theme.id: self.select(theme_id, focus=False))
            tile.bind("<Return>", lambda _event: self.apply())
            tile.bind("<space>", lambda _event: self.apply())
        detail = ui.Panel(self, background=ui.BG, padding=13)
        detail.pack(fill="x", padx=24, pady=(2, 16))
        self.name_var = tk.StringVar(self)
        self.description_var = tk.StringVar(self)
        tk.Label(detail.body, textvariable=self.name_var, bg=ui.SURFACE, fg=ui.TEXT,
                 font=ui.font(11, "bold")).pack(anchor="w")
        tk.Label(detail.body, textvariable=self.description_var, bg=ui.SURFACE, fg=ui.SECONDARY,
                 font=ui.font(9), wraplength=available - 100, justify="left").pack(anchor="w", pady=(5, 0))
        footer = tk.Frame(self, bg=ui.BG)
        footer.pack(fill="x", padx=24, pady=(0, 22))
        tk.Label(footer, text="应用后自动记住，下次打开继续使用。", bg=ui.BG, fg=ui.MUTED,
                 font=ui.font(9)).pack(side="left")
        self.apply_button = ui.Button(footer, text="应用主题", icon="check", variant="primary", command=self.apply)
        self.apply_button.pack(side="right")
        ui.Button(footer, text="取消", variant="ghost", command=self.close).pack(side="right", padx=(0, 8))

        self.bind("<Escape>", lambda _event: self.close())
        self.bind("<Left>", lambda _event: self._move(-1))
        self.bind("<Right>", lambda _event: self._move(1))
        self.bind("<Up>", lambda _event: self._move(-self._columns))
        self.bind("<Down>", lambda _event: self._move(self._columns))
        self.protocol("WM_DELETE_WINDOW", self.close)
        self.select(self._selected_id, focus=False)
        self.update_idletasks()
        width, height = self.winfo_reqwidth(), self.winfo_reqheight()
        x = max(0, min(parent.winfo_rootx() + (parent.winfo_width() - width) // 2,
                       self.winfo_screenwidth() - width - 12))
        y = max(0, min(parent.winfo_rooty() + (parent.winfo_height() - height) // 2,
                       self.winfo_screenheight() - height - 50))
        self.geometry(f"{width}x{height}+{x}+{y}")
        self.deiconify()
        self.lift()
        self._previous_grab = self.grab_current()
        self.grab_set()
        self._tiles[self._selected_id].focus_force()

    def _paint(self, theme_id: str):
        tile = self._tiles[theme_id]
        theme = get_theme(theme_id)
        selected = theme_id == self._selected_id
        width, height = self._tile_width, self._tile_height
        image = ui.rounded_image(width, height, min(12, ui.get_theme().radius), ui.SURFACE, ui.BG,
                                 ui.emphasis(ui.SURFACE) if selected else ui.LINE, border_width=2 if selected else 1).copy()
        preview = render_preview(theme, width - 16, 87)
        mask = Image.new("L", preview.size)
        ImageDraw.Draw(mask).rounded_rectangle((0, 0, preview.width - 1, preview.height - 1),
                                               radius=min(6, theme.radius), fill=255)
        image.paste(preview, (8, 8), mask)
        photo = ImageTk.PhotoImage(image, master=self)
        self._photos[theme_id] = photo
        tile.delete("all")
        tile.create_image(0, 0, image=photo, anchor="nw")
        tile.create_text(13, 112, text=theme.name, anchor="w", font=ui.font(10, "bold"),
                         fill=ui.emphasis(ui.SURFACE) if selected else ui.TEXT)
        tile.create_text(13, 133, text=theme.tagline, anchor="w", font=ui.font(8), fill=ui.SECONDARY)
        if theme_id == self._current:
            tile.create_oval(width - 18, 105, width - 12, 111, fill=ui.emphasis(ui.SURFACE), outline="")

    def select(self, theme_id: str, *, focus: bool = True):
        self._selected_id = get_theme(theme_id).id
        theme = get_theme(self._selected_id)
        self.name_var.set(f"{theme.name}  /  {theme.english}")
        self.description_var.set(theme.description)
        for item in CATALOG:
            self._paint(item.id)
        if focus:
            self._tiles[self._selected_id].focus_set()
        return "break"

    def _move(self, delta: int):
        ids = [theme.id for theme in CATALOG]
        self.select(ids[(ids.index(self._selected_id) + delta) % len(ids)])
        return "break"

    def apply(self):
        selected = self._selected_id
        self.close()
        self._on_apply(selected)
        return "break"

    def close(self):
        if self._closed:
            return
        self._closed = True
        try:
            if self.grab_current() is self:
                self.grab_release()
            if self._previous_grab is not None and self._previous_grab.winfo_exists():
                self._previous_grab.grab_set()
            self._owner.focus_set()
        except tk.TclError:
            pass
        self.destroy()
