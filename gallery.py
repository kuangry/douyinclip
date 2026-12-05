"""Local video shelf. All Tk operations stay on the owning UI thread."""
from __future__ import annotations

from pathlib import Path
import queue
import re
import threading
import tkinter as tk
from tkinter import ttk
from typing import Callable

from PIL import Image, ImageDraw, ImageOps, ImageTk
from tkinter import font as tkfont

import ui_theme as ui

from video_library import VideoEntry, VideoLibrary

PAGE_SIZE = 48


def duration_label(seconds: float) -> str:
    total = max(0, int(seconds or 0))
    if not total:
        return ""
    minutes, seconds = divmod(total, 60)
    hours, minutes = divmod(minutes, 60)
    return f"{hours}:{minutes:02}:{seconds:02}" if hours else f"{minutes:02}:{seconds:02}"


def compact_title(text: str, limit: int = 30) -> str:
    value = " ".join(str(text).replace("\x00", "").split())
    return value if len(value) <= limit else value[:limit - 1] + "…"


class GalleryView(tk.Frame):
    def __init__(self, parent: tk.Misc, *, library: VideoLibrary, folder_var: tk.StringVar,
                 on_download: Callable[[], None], on_choose_folder: Callable[[], None],
                 on_open_folder: Callable[[], None],
                 on_browse: Callable[[], None] | None = None,
                 on_play: Callable[[Path, str], None] | None = None) -> None:
        super().__init__(parent, background=ui.BG)
        self.library = library
        self.folder_var = folder_var
        self.on_download = on_download
        self.on_choose_folder = on_choose_folder
        self.on_open_folder = on_open_folder
        self.on_browse = on_browse or (lambda: self.set_favorites(False))
        self.on_play = on_play
        self.entries: list[VideoEntry] = []
        self.filtered: list[VideoEntry] = []
        self._closed = False
        self._hovered: str | None = None
        self._collection_width = 0
        self._icon_refs = []
        self._favorites_only = False
        self._collection = None
        self._limit = PAGE_SIZE
        self._columns = 0
        self._card_width = 0
        self._generation = 0
        self._serial = 0
        self._pending = 0
        self._scan_cancel = threading.Event()
        self._stop = threading.Event()
        self._tasks: queue.PriorityQueue = queue.PriorityQueue()
        self._thumbnail_tasks: queue.Queue = queue.Queue()
        self._results: queue.Queue = queue.Queue()
        self._worker: threading.Thread | None = None
        self._thumbnail_worker: threading.Thread | None = None
        self._poll_after: str | None = None
        self._layout_after: str | None = None
        self._filter_after: str | None = None
        self._notice_after: str | None = None
        self._theme_after: str | None = None
        self._cards: dict[str, tuple[tk.Canvas, ui.Button, VideoEntry]] = {}
        self._menu_buttons: dict[str, ui.Button] = {}
        self._photos: dict[str, ImageTk.PhotoImage] = {}
        self._cover_paths: dict[str, Path | None] = {}
        self._requested: set[str] = set()
        self.search_var = tk.StringVar(self)
        self.sort_var = tk.StringVar(self, "最近下载")
        self.notice_var = tk.StringVar(self, "")
        self.count_var = tk.StringVar(self, "正在读取视频目录…")
        self._build()
        self.search_var.trace_add("write", self._search_changed)
        self.bind("<Destroy>", self._on_destroy, add="+")

    @property
    def idle(self) -> bool:
        return self._pending == 0

    @property
    def worker_alive(self) -> bool:
        return self._worker is not None and self._worker.is_alive()

    def _button(self, parent, text, command, *, primary=False):
        return ui.Button(parent, text=text, command=command, variant="primary" if primary else "secondary")

    def apply_theme(self) -> None:
        """Rebuild only presentation widgets while keeping library work alive."""
        if self._closed:
            return
        old_count = self.count_var.get()
        try:
            old_y = self.canvas.yview()[0]
        except (AttributeError, tk.TclError, IndexError):
            old_y = 0.0
        popup = getattr(self.winfo_toplevel(), "_theme_popup", None)
        if popup is not None:
            popup.close(restore_focus=False)
        for name in ("_filter_after", "_layout_after", "_notice_after", "_theme_after"):
            token = getattr(self, name)
            if token:
                try:
                    self.after_cancel(token)
                except tk.TclError:
                    pass
            setattr(self, name, None)
        self._cards.clear()
        self._photos.clear()
        self._menu_buttons.clear()
        self._icon_refs.clear()
        for child in self.winfo_children():
            child.destroy()
        self.configure(bg=ui.BG)
        self._build()
        self.heading.configure(text="我的收藏" if self._favorites_only else "我的视频")
        if self.notice_var.get():
            self._notice_frame.pack(fill="x", padx=32, pady=(0, 14), before=self.canvas.master)
            self._notice_after = self.after(6000, self._hide_notice)
        self._placeholder()
        self._apply_filter()
        self.count_var.set(old_count)
        def restore_scroll():
            self._theme_after = None
            if not self._closed:
                self.canvas.yview_moveto(old_y)
        self._theme_after = self.after_idle(restore_scroll)

    def _build(self):
        header = tk.Frame(self, bg=ui.BG, padx=32, pady=26)
        header.pack(fill="x")
        top = tk.Frame(header, bg=ui.BG)
        top.pack(fill="x")
        labels = tk.Frame(top, bg=ui.BG)
        labels.pack(side="left", anchor="w")
        self.heading = tk.Label(labels, text="我的视频", font=ui.font(22, "bold", title=True), fg=ui.TEXT, bg=ui.BG)
        self.heading.pack(anchor="w")
        self.subtitle = tk.Label(labels, text=ui.get_theme().tagline, font=ui.font(10),
                                 fg=ui.SECONDARY, bg=ui.BG)
        self.subtitle.pack(anchor="w", pady=(7, 0))
        actions = tk.Frame(top, bg=ui.BG)
        actions.pack(side="right", anchor="center")
        self.choose_action = ui.Button(actions, text="选择目录", icon="folder", command=self.on_choose_folder)
        self.choose_action.pack(side="left", padx=(0, 10))
        self.download_action = ui.Button(actions, text="下载视频", icon="plus", command=self.on_download, variant="primary")
        self.download_action.pack(side="left")

        ui.MotifStrip(header, height=30).pack(fill="x", pady=(13, 0))

        toolbar = tk.Frame(header, bg=ui.BG)
        toolbar.pack(fill="x", pady=(26, 0))
        search = tk.Frame(toolbar, bg=ui.BG, height=42)
        search.pack(side="left", fill="x", expand=True, padx=(0, 12))
        search.pack_propagate(False)
        self._search_canvas = tk.Canvas(search, bg=ui.BG, highlightthickness=0, borderwidth=0)
        self._search_canvas.place(x=0, y=0, relwidth=1, relheight=1)
        self._search_image = None
        def paint_search(event):
            self._search_image = ImageTk.PhotoImage(ui.rounded_image(max(1, event.width), 42, 10,
                                                                  ui.SURFACE, ui.BG, ui.LINE), master=self)
            self._search_canvas.delete("all")
            self._search_canvas.create_image(0, 0, image=self._search_image, anchor="nw")
        search.bind("<Configure>", paint_search)
        search_icon = ui.icon_photo(self, "search", 18)
        self._icon_refs.append(search_icon)
        tk.Label(search, image=search_icon, bg=ui.SURFACE).place(x=14, y=11, width=18, height=20)
        self.search_entry = tk.Entry(search, textvariable=self.search_var, font=ui.font(10),
                                     bg=ui.SURFACE, fg=ui.TEXT, insertbackground=ui.ACCENT, relief="flat",
                                     highlightthickness=0, selectbackground=ui.SELECT)
        self.search_entry.place(x=42, y=10, relwidth=1, width=-96, height=23)
        self.search_placeholder = tk.Label(self.search_entry, text="搜索标题、作者或文件名", fg=ui.MUTED,
                                          bg=ui.SURFACE, font=ui.font(10), cursor="xterm")
        self.search_placeholder.place(x=0, rely=0.5, anchor="w")
        self.search_placeholder.bind("<Button-1>", lambda _event: self.search_entry.focus_set())
        self.search_entry.bind("<FocusIn>", lambda _event: self._placeholder())
        self.search_entry.bind("<FocusOut>", lambda _event: self._placeholder())
        tk.Label(search, text="Ctrl F", fg=ui.MUTED, bg=ui.SURFACE, font=ui.font(8)).place(relx=1, x=-13, rely=.5, anchor="e")
        self.sort_menu = ui.Button(toolbar, text=self.sort_var.get(), icon="chevron_down", command=self._sort_popup, width=128, height=42)
        self.sort_menu.pack(side="left", padx=(0, 8))
        self.refresh_action = ui.Button(toolbar, icon="refresh", variant="icon", command=self.refresh, width=42, height=42)
        self.refresh_action.pack(side="left")
        self.collections = tk.Frame(header, bg=ui.BG)
        self.collections.pack(fill="x", pady=(17, 0))
        self._build_collections()

        self._notice_frame = tk.Frame(self, bg=ui.SELECT, padx=14, pady=9)
        tk.Label(self._notice_frame, textvariable=self.notice_var, fg=ui.emphasis(ui.SELECT), bg=ui.SELECT,
                 font=ui.font(9), anchor="w", wraplength=750).pack(fill="x")

        viewport = tk.Frame(self, bg=ui.BG)
        viewport.pack(fill="both", expand=True, padx=(32, 17), pady=(0, 0))
        viewport.rowconfigure(0, weight=1)
        viewport.columnconfigure(0, weight=1)
        viewport.columnconfigure(1, minsize=13)
        self.canvas = tk.Canvas(viewport, bg=ui.BG, highlightthickness=0, yscrollincrement=24)
        self.canvas.grid(row=0, column=0, sticky="nsew")
        self._scrollbar = ttk.Scrollbar(viewport, orient="vertical", command=self.canvas.yview, style="Shelf.Vertical.TScrollbar")
        self._scrollbar.grid(row=0, column=1, sticky="ns", padx=(7, 0))
        self.canvas.configure(yscrollcommand=self._scroll_changed)
        self.grid_frame = tk.Frame(self.canvas, bg=ui.BG)
        self._window = self.canvas.create_window((0, 0), window=self.grid_frame, anchor="nw")
        self.grid_frame.bind("<Configure>", lambda _event: self.canvas.configure(scrollregion=self.canvas.bbox("all")))
        self.canvas.bind("<Configure>", self._viewport_changed)
        self.empty_frame = tk.Frame(self.grid_frame, bg=ui.BG)
        illustration = tk.Canvas(self.empty_frame, width=140, height=110, bg=ui.BG, highlightthickness=0)
        illustration.pack(pady=(26, 8))
        image = Image.new("RGB", (140, 110), ui.BG)
        draw = ImageDraw.Draw(image)
        draw.rounded_rectangle((30, 11, 110, 91), radius=24, fill=ui.SURFACE)
        image.paste(ui.icon_image("collection", 42, ui.emphasis(ui.BG)), (49, 30), ui.icon_image("collection", 42, ui.emphasis(ui.BG)))
        self._empty_photo = ImageTk.PhotoImage(image, master=self)
        illustration.create_image(0, 0, image=self._empty_photo, anchor="nw")
        self.empty_title = tk.Label(self.empty_frame, text="还没有视频", font=ui.font(17, "bold", title=True), fg=ui.TEXT, bg=ui.BG)
        self.empty_title.pack()
        self.empty_hint = tk.Label(self.empty_frame, text="下载喜欢的视频，或打开已有的视频目录。", font=ui.font(10),
                                   fg=ui.SECONDARY, bg=ui.BG, wraplength=480, justify="center")
        self.empty_hint.pack(pady=(10, 23))
        empty_actions = tk.Frame(self.empty_frame, bg=ui.BG)
        empty_actions.pack(pady=(0, 34))
        self.empty_action = ui.Button(empty_actions, text="下载第一个视频", icon="plus", command=self.on_download, variant="primary")
        self.empty_action.pack(side="left", padx=(0, 10))
        self.empty_choose = ui.Button(empty_actions, text="打开视频目录", icon="folder", command=self.on_choose_folder)
        self.empty_choose.pack(side="left")
        self.more_button = ui.Button(self.grid_frame, text="加载更多视频", command=self._load_more, variant="secondary")
        footer = tk.Frame(self, bg=ui.BG, padx=32, pady=13)
        footer.pack(fill="x")
        tk.Label(footer, textvariable=self.count_var, bg=ui.BG, fg=ui.MUTED, font=ui.font(9)).pack(side="left")
        tk.Label(footer, text="仅保存在本机", bg=ui.BG, fg=ui.MUTED, font=ui.font(9)).pack(side="right")

    def _scroll_changed(self, first, last):
        self._scrollbar.set(first, last)
        if float(first) <= 0 and float(last) >= 1:
            self._scrollbar.grid_remove()
        else:
            self._scrollbar.grid()

    def _sort_popup(self):
        items = [ui.MenuItem(label, lambda value=label: self._set_sort(value),
                          checked=label == self.sort_var.get())
                 for label in ("最近下载", "标题 A-Z", "文件大小")]
        return ui.PopupMenu(self, items, width=180).show(self.sort_menu)

    def _set_sort(self, value):
        self.sort_var.set(value)
        self.sort_menu.configure(text=value)
        self._apply_filter()

    def set_favorites(self, enabled: bool):
        if enabled != self._favorites_only:
            self._collection = None
            self.search_var.set("")
            self._build_collections()
        self._favorites_only = enabled
        self.heading.configure(text="我的收藏" if enabled else "我的视频")
        self._limit = PAGE_SIZE
        self._apply_filter()

    def _build_collections(self):
        for child in self.collections.winfo_children():
            child.destroy()
        choices = [("全部视频", None)]
        if any(not entry.collection for entry in self.entries):
            choices.append(("根目录", ""))
        choices.extend((compact_title(name.replace("\\", " / "), 15), name)
                       for name in sorted({entry.collection for entry in self.entries if entry.collection}))
        if self._collection is not None and self._collection not in {value for _, value in choices}:
            self._collection = None
        try:
            canvas_width = self.canvas.winfo_width() if self.canvas.winfo_exists() else 0
        except (AttributeError, tk.TclError):
            canvas_width = 0
        available = max(400, canvas_width or self.winfo_width() - 64)
        self._collection_width = available
        x, row = 0, 0
        for label, value in choices:
            button = ui.Button(self.collections, text=label, variant="chip", height=32,
                            icon="folder" if value is not None else None,
                            selected=value == self._collection,
                            command=lambda current=value: self._select_collection(current))
            width = int(button.cget("width"))
            if x and x + width > available:
                row += 1
                x = 0
            button.place(x=x, y=row * 38, width=width, height=32)
            x += width + 8
        self.collections.configure(height=(row + 1) * 38)

    def _select_collection(self, collection):
        self._collection = collection
        self._limit = PAGE_SIZE
        self._build_collections()
        self._apply_filter()

    def _placeholder(self):
        if self.search_var.get() or self.focus_get() is self.search_entry:
            self.search_placeholder.place_forget()
        else:
            self.search_placeholder.place(x=0, rely=0.5, anchor="w")

    def _search_changed(self, *_):
        self._placeholder()
        if self._filter_after:
            self.after_cancel(self._filter_after)
        self._filter_after = self.after(140, self._apply_filter)

    def _apply_filter(self):
        if self._filter_after is not None:
            self.after_cancel(self._filter_after)
        self._filter_after = None
        if self._closed:
            return
        query = self.search_var.get().strip().casefold()
        self.filtered = [entry for entry in self.entries
                         if (not self._favorites_only or entry.favorite)
                         and (self._collection is None or entry.collection == self._collection)
                         and (not query or query in f"{entry.title} {entry.author} {entry.path.name}".casefold())]
        if self.sort_var.get() == "标题 A-Z":
            self.filtered.sort(key=lambda entry: (entry.title.casefold(), str(entry.path)))
        elif self.sort_var.get() == "文件大小":
            self.filtered.sort(key=lambda entry: entry.size, reverse=True)
        else:
            self.filtered.sort(key=lambda entry: entry.added_at or entry.modified, reverse=True)
        self._render()
        self.count_var.set(f"{len(self.filtered)} 个视频" + (f" / 共 {len(self.entries)} 个" if len(self.filtered) != len(self.entries) else "")
                           + ("  ·  正在生成封面…" if self._pending else ""))
        self.canvas.yview_moveto(0)

    def _viewport_changed(self, event):
        if self._closed:
            return
        self.canvas.itemconfigure(self._window, width=event.width)
        if abs(event.width - self._collection_width) > 24:
            self._build_collections()
        if self._layout_after:
            self.after_cancel(self._layout_after)
        self._layout_after = self.after(100, self._render)

    def _render(self):
        if self._layout_after is not None:
            self.after_cancel(self._layout_after)
        self._layout_after = None
        if self._closed:
            return
        width = max(360, self.canvas.winfo_width() - 2)
        gap = 18
        columns = max(2, min(6, (width + gap) // 212))
        card_width = max(156, (width - (columns - 1) * gap) // columns)
        self._columns, self._card_width = columns, card_width
        for canvas, _, _ in self._cards.values():
            canvas.master.destroy()
        self._cards.clear()
        self._menu_buttons.clear()
        self._photos.clear()
        self.empty_frame.grid_forget()
        self.more_button.grid_forget()
        for column in range(6):
            self.grid_frame.columnconfigure(column, weight=0, minsize=0)
        if not self.filtered:
            self.grid_frame.columnconfigure(0, weight=1, minsize=width)
            self.empty_frame.grid(row=0, column=0, sticky="nsew", pady=(12, 0))
            if self.entries:
                self.empty_title.configure(text="还没有收藏" if self._favorites_only and not self.search_var.get() and self._collection is None else "没有找到匹配的视频")
                self.empty_hint.configure(text="点亮视频下方的星标，把喜欢的内容收进来。" if self._favorites_only else "试试其他关键词，或查看全部视频。")
                self.empty_action.configure(text="查看全部视频", icon="grid", command=self.clear_filters)
                self.empty_choose.pack_forget()
            else:
                self.empty_title.configure(text="还没有视频")
                self.empty_hint.configure(text="下载喜欢的视频，或打开已有的视频目录。")
                self.empty_action.configure(text="下载第一个视频", icon="plus", command=self.on_download)
                self.empty_choose.pack(side="left")
            return
        for index, entry in enumerate(self.filtered[:self._limit]):
            self._create_card(entry, index // columns, index % columns, card_width)
        if len(self.filtered) > self._limit:
            self.more_button.grid(row=(min(self._limit, len(self.filtered)) + columns - 1) // columns,
                                  column=0, columnspan=columns, pady=(8, 20))

    def clear_filters(self):
        self.search_var.set("")
        self._collection = None
        self.on_browse()
        self._build_collections()
        self._apply_filter()

    def _create_card(self, entry, row, column, width):
        key = entry.key
        height = round(width * 1.35)
        card = tk.Frame(self.grid_frame, bg=ui.BG, width=width)
        card.grid(row=row, column=column, sticky="nw", padx=(0, 18 if column < self._columns - 1 else 0), pady=(0, 24))
        cover = tk.Canvas(card, width=width, height=height, bg=ui.BG,
                          highlightthickness=0, highlightbackground=ui.LINE,
                          borderwidth=0, cursor="hand2", takefocus=True)
        cover.pack()
        cover.bind("<Button-1>", lambda _event, item=entry: self.play(item))
        cover.bind("<Return>", lambda _event, item=entry: self.play(item))
        cover.bind("<Enter>", lambda _event, current=key: self._cover_hover(current, True))
        cover.bind("<Leave>", lambda _event, current=key: self._cover_hover(current, False))
        cover.bind("<FocusIn>", lambda _event, current=key: self._cover_hover(current, True))
        cover.bind("<FocusOut>", lambda _event, current=key: self._cover_hover(current, False))
        text_area = tk.Frame(card, bg=ui.BG, width=width, height=82)
        text_area.pack(fill="x")
        text_area.pack_propagate(False)
        # File IDs belong to the on-disk name, not the visual title.
        title_text = re.sub(r"_\d{15,22}(?: \(\d+\))?$", "", entry.title).strip() or entry.title
        caption = title_text.split("#", 1)[0].strip()
        title_text = self._two_lines(caption or title_text, width)
        title = tk.Label(text_area, text=title_text, font=ui.font(10, title=True), fg=ui.TEXT, bg=ui.BG,
                         justify="left", anchor="nw", cursor="hand2")
        title.place(x=0, y=10, width=width, height=43)
        title.bind("<Button-1>", lambda _event, item=entry: self.play(item))
        detail = entry.author or entry.collection or "本地视频"
        detail_label = tk.Label(text_area, text=self._fit_text(detail, width - 64, 9), fg=ui.MUTED,
                                bg=ui.BG, font=ui.font(9), anchor="w")
        detail_label.place(x=0, y=56, width=width - 64, height=20)
        favorite = ui.Button(text_area, icon="star_fill" if entry.favorite else "star", variant="icon", width=28, height=28,
                          command=lambda item=entry: self.toggle_favorite(item))
        favorite.place(x=width - 61, y=51)
        if entry.favorite:
            favorite.configure(fg=ui.emphasis(ui.BG))
        menu = ui.Button(text_area, icon="more", variant="icon", width=28, height=28,
                      command=lambda item=entry: self._item_menu(item))
        menu.place(x=width - 28, y=51)
        self._menu_buttons[key] = menu
        self._cards[key] = (cover, favorite, entry)
        self._paint_cover(key, self._cover_paths.get(key))
        if key not in self._cover_paths and key not in self._requested:
            self._requested.add(key)
            self._submit("thumbnail", {"entry": entry}, priority=5)

    def _fit_text(self, value, width, size=10, *, title=False):
        measure = tkfont.Font(self, font=ui.font(size, title=title)).measure
        value = " ".join(str(value).split())
        if measure(value) <= width:
            return value
        while value and measure(value + "…") > width:
            value = value[:-1]
        return value + "…"

    def _two_lines(self, value, width):
        value = " ".join(str(value).split())
        measure = tkfont.Font(self, font=ui.font(10, title=True)).measure
        first = ""
        while value and measure(first + value[0]) <= width:
            first, value = first + value[0], value[1:]
        return first + ("\n" + self._fit_text(value, width, title=True) if value else "")

    def _cover_hover(self, key, hovering):
        self._hovered = key if hovering else None
        self._paint_cover(key, self._cover_paths.get(key))

    def _paint_cover(self, key: str, path: Path | None):
        card = self._cards.get(key)
        if card is None or self._closed:
            return
        cover, _, entry = card
        width, height = int(cover["width"]), int(cover["height"])
        cover.delete("all")
        image = Image.new("RGBA", (width, height), ui.SURFACE)
        if path:
            try:
                with Image.open(path) as source:
                    image = ImageOps.fit(source.convert("RGB"), (width, height), method=Image.Resampling.LANCZOS,
                                         centering=(.5, .32)).convert("RGBA")
            except (OSError, ValueError):
                path = None
        draw_layer = Image.new("RGBA", image.size)
        draw = ImageDraw.Draw(draw_layer)
        if path:
            for y in range(max(0, height - 62), height):
                draw.line((0, y, width, y), fill=(4, 10, 7, int(130 * (y - height + 62) / 62)))
        else:
            icon = ui.icon_image("film", 36, ui.MUTED)
            draw_layer.paste(icon, ((width - 36) // 2, height // 2 - 35), icon)
        if self._hovered == key:
            draw.rectangle((0, 0, width, height), fill=(0, 0, 0, 42))
            center = width / 2, height / 2
            draw.ellipse((center[0] - 23, center[1] - 23, center[0] + 23, center[1] + 23), fill=(235, 246, 238, 235))
            play = ui.icon_image("play", 23, "#18251D")
            draw_layer.paste(play, (round(center[0] - 10), round(center[1] - 11)), play)
        if entry.favorite:
            draw.rounded_rectangle((width - 35, 10, width - 10, 35), radius=9, fill=(15, 23, 18, 195))
            mark = ui.icon_image("star_fill", 14, ui.emphasis("#0F1712"))
            draw_layer.paste(mark, (width - 29, 15), mark)
        image = Image.alpha_composite(image, draw_layer)
        radius = ui.get_theme().cover_radius
        mask = Image.new("L", (width * 3, height * 3))
        ImageDraw.Draw(mask).rounded_rectangle((0, 0, width * 3 - 1, height * 3 - 1),
                                               radius=radius * 3, fill=255)
        mask = mask.resize((width, height), Image.Resampling.LANCZOS)
        background = Image.new("RGB", image.size, ui.BG)
        background.paste(image, (0, 0), mask)
        ImageDraw.Draw(background).rounded_rectangle((0, 0, width - 1, height - 1), radius=radius,
                                                      outline=ui.LINE, width=ui.get_theme().border_width)
        photo = ImageTk.PhotoImage(background, master=self)
        self._photos[key] = photo
        cover.create_image(0, 0, image=photo, anchor="nw")
        if not path:
            cover.create_text(width / 2, height / 2 + 20,
                              text="正在生成封面" if key in self._requested else "暂无封面",
                              font=ui.font(9), fill=ui.MUTED)
        duration = duration_label(entry.duration)
        if duration:
            cover.create_text(width - 12, height - 17, text=duration, font=ui.font(9), fill="#F4F7F4", anchor="e")

    def _item_menu(self, entry):
        items = [
            ui.MenuItem("播放视频", lambda: self.play(entry), icon="play"),
            ui.MenuItem("取消收藏" if entry.favorite else "标记收藏",
                     lambda: self.toggle_favorite(entry), icon="star_fill" if entry.favorite else "star"),
            None,
            ui.MenuItem("打开所在文件夹", lambda: self.open_location(entry), icon="folder"),
            ui.MenuItem("复制文件路径", lambda: self.copy_path(entry), icon="clipboard"),
        ]
        menu = ui.PopupMenu(self, items, width=216)
        anchor = self._menu_buttons.get(entry.key)
        if anchor is not None:
            return menu.show(anchor)
        return menu.show(x=self.winfo_pointerx(), y=self.winfo_pointery())

    def play(self, entry):
        try:
            if not entry.path.is_file():
                raise FileNotFoundError()
            if self.on_play is not None:
                self.on_play(entry.path, entry.title)
            else:
                self.notify("内置播放器尚未就绪，请重新打开程序。")
        except (OSError, AttributeError, ValueError):
            self.notify("无法打开视频，文件可能已被移动；请刷新目录后重试。")

    def open_location(self, entry):
        import os
        try:
            os.startfile(str(entry.path.parent))
        except (OSError, AttributeError, ValueError):
            self.notify("无法打开所在文件夹，请检查文件是否仍在原位置。")

    def copy_path(self, entry):
        try:
            self.clipboard_clear()
            self.clipboard_append(str(entry.path))
            self.notify("视频路径已复制。")
        except tk.TclError:
            self.notify("暂时无法访问剪贴板。")

    def toggle_favorite(self, entry):
        self._submit("favorite", {"path": entry.path, "value": not entry.favorite}, priority=1)

    def _load_more(self):
        self._limit += PAGE_SIZE
        self._render()

    def notify(self, message):
        if self._closed:
            return
        self.notice_var.set(message)
        self._notice_frame.pack(fill="x", padx=32, pady=(0, 14), before=self.canvas.master)
        if self._notice_after:
            self.after_cancel(self._notice_after)
        self._notice_after = self.after(6000, self._hide_notice)

    def _hide_notice(self):
        self._notice_after = None
        self.notice_var.set("")
        self._notice_frame.pack_forget()

    def refresh(self):
        if self._closed:
            return
        self._scan_cancel.set()
        self._scan_cancel = threading.Event()
        self._generation += 1
        self._requested.clear()
        self._cover_paths.clear()
        self._limit = PAGE_SIZE
        self.count_var.set("正在读取视频目录…")
        value = self.folder_var.get().strip()
        if not value:
            self.entries = []
            self._apply_filter()
            self.notify("请选择视频保存目录。")
            return
        self._submit("scan", {"folder": Path(value).expanduser(), "cancel": self._scan_cancel}, priority=0)

    def add_download(self, path: Path, *, title="", author="", duration=0, video_id=""):
        self._submit("record", {"path": Path(path), "title": title, "author": author,
                                "duration": duration, "video_id": video_id}, priority=0)

    def _submit(self, kind, payload, *, priority):
        if self._closed:
            return
        self._serial += 1
        self._pending += 1
        task = (priority, self._serial, self._generation, kind, payload)
        if kind == "thumbnail":
            self._thumbnail_tasks.put(task)
            if self._thumbnail_worker is None:
                self._thumbnail_worker = threading.Thread(target=self._cover_work, name="DouyinClip-Covers", daemon=True)
                self._thumbnail_worker.start()
        else:
            self._tasks.put(task)
            if self._worker is None:
                self._worker = threading.Thread(target=self._work, name="DouyinClip-Library", daemon=True)
                self._worker.start()
        if self._poll_after is None:
            self._poll_after = self.after(40, self._drain)

    def _cover_work(self):
        # Shell codec calls have no cancellation API. This daemon owns only
        # disposable cover cache work, never Tk or durable library writes.
        while not self._stop.is_set():
            try:
                _, _, generation, _, payload = self._thumbnail_tasks.get(timeout=0.2)
            except queue.Empty:
                continue
            if self._stop.is_set():
                return
            if generation != self._generation:
                self._results.put((generation, "skip", None))
                continue
            try:
                path = self.library.thumbnail(payload["entry"])
            except Exception:
                path = None
            self._results.put((generation, "thumbnail", (payload["entry"].key, path)))

    def _work(self):
        while True:
            try:
                _, _, generation, kind, payload = self._tasks.get(timeout=0.2)
            except queue.Empty:
                if self._stop.is_set():
                    return
                continue
            if (self._stop.is_set() and kind not in ("record", "favorite")) or (
                    kind in ("thumbnail", "scan") and generation != self._generation):
                self._results.put((generation, "skip", None))
                continue
            try:
                if kind == "scan":
                    result = self.library.scan(payload["folder"], cancel_event=payload["cancel"])
                elif kind == "thumbnail":
                    result = (payload["entry"].key, self.library.thumbnail(payload["entry"]))
                elif kind == "record":
                    result = self.library.record_download(**payload)
                else:
                    self.library.set_favorite(payload["path"], payload["value"])
                    result = payload["value"]
                self._results.put((generation, kind, result))
            except Exception:
                if kind == "thumbnail":
                    self._results.put((generation, "thumbnail", (payload["entry"].key, None)))
                else:
                    self._results.put((generation, "error", kind))

    def _drain(self):
        self._poll_after = None
        if self._closed:
            return
        for _ in range(100):
            try:
                generation, kind, result = self._results.get_nowait()
            except queue.Empty:
                break
            self._pending = max(0, self._pending - 1)
            if generation != self._generation and kind not in ("record", "favorite") and not (
                    kind == "error" and result in ("record", "favorite")):
                continue
            if kind == "scan":
                self.entries = result
                self._build_collections()
                self._apply_filter()
            elif kind == "thumbnail":
                key, path = result
                self._requested.discard(key)
                self._cover_paths[key] = path
                self._paint_cover(key, path)
            elif kind in ("record", "favorite"):
                self.refresh()
                if kind == "record":
                    self.notify("下载完成，已加入视频库。点击封面即可播放。")
            elif kind == "error":
                if result == "scan":
                    self.entries = []
                    self._apply_filter()
                    self.notify("无法读取视频目录，请选择有效的文件夹后重试。")
                elif result in ("record", "favorite"):
                    self.notify("视频文件已保留，但未能保存收藏信息，请检查本机数据目录。")
        if not self._pending:
            self.count_var.set(f"{len(self.filtered)} 个视频" + (f" / 共 {len(self.entries)} 个" if len(self.filtered) != len(self.entries) else ""))
        elif self._poll_after is None:
            self._poll_after = self.after(40, self._drain)

    def on_mousewheel(self, event):
        if self._closed:
            return None
        self.canvas.yview_scroll(-int(event.delta / 120), "units")
        return "break"

    def close(self):
        if self._closed:
            return
        self._closed = True
        popup = getattr(self.winfo_toplevel(), "_theme_popup", None)
        if popup is not None:
            popup.close(restore_focus=False)
        self._stop.set()
        self._scan_cancel.set()
        for token in (self._poll_after, self._layout_after, self._filter_after, self._notice_after, self._theme_after):
            if token:
                try:
                    self.after_cancel(token)
                except tk.TclError:
                    pass
        self._poll_after = self._layout_after = self._filter_after = self._notice_after = self._theme_after = None

    def _on_destroy(self, event):
        if event.widget is self:
            self.close()
