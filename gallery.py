"""Local video shelf. All Tk operations stay on the owning UI thread."""
from __future__ import annotations

from pathlib import Path
import queue
import threading
import tkinter as tk
from tkinter import ttk
from typing import Callable

from PIL import Image, ImageDraw, ImageOps, ImageTk

from video_library import VideoEntry, VideoLibrary

BACKGROUND = "#111216"
SURFACE = "#1B1D23"
SURFACE_HOVER = "#242730"
TEXT = "#F4F4F5"
SECONDARY = "#91949F"
ACCENT = "#F5CF54"
BORDER = "#30323B"
FONT = "Microsoft YaHei UI"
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
                 on_browse: Callable[[], None] | None = None) -> None:
        super().__init__(parent, background=BACKGROUND)
        self.library = library
        self.folder_var = folder_var
        self.on_download = on_download
        self.on_choose_folder = on_choose_folder
        self.on_open_folder = on_open_folder
        self.on_browse = on_browse or (lambda: self.set_favorites(False))
        self.entries: list[VideoEntry] = []
        self.filtered: list[VideoEntry] = []
        self._closed = False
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
        self._cards: dict[str, tuple[tk.Canvas, tk.Button, VideoEntry]] = {}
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
        return tk.Button(parent, text=text, command=command, font=(FONT, 10, "bold" if primary else "normal"),
                         bg=ACCENT if primary else SURFACE, fg="#191A1E" if primary else TEXT,
                         activebackground="#FFE084" if primary else SURFACE_HOVER,
                         activeforeground="#191A1E" if primary else TEXT,
                         relief="flat", borderwidth=0, padx=16, pady=10, cursor="hand2",
                         highlightthickness=1, highlightbackground=ACCENT if primary else BORDER,
                         highlightcolor=ACCENT)

    def _build(self):
        header = tk.Frame(self, bg=BACKGROUND, padx=28, pady=23)
        header.pack(fill="x")
        title_row = tk.Frame(header, bg=BACKGROUND)
        title_row.pack(fill="x")
        self.heading = tk.Label(title_row, text="我的视频", font=(FONT, 24, "bold"), fg=TEXT, bg=BACKGROUND)
        self.heading.pack(side="left", anchor="w")
        self.download_action = self._button(title_row, "＋  下载视频", self.on_download, primary=True)
        self.download_action.pack(side="right", padx=(10, 0))
        self.choose_action = self._button(title_row, "选择视频目录", self.on_choose_folder)
        self.choose_action.pack(side="right")
        tk.Label(header, text="下载后自动收录，喜欢的内容随时回看。", font=(FONT, 10),
                 fg=SECONDARY, bg=BACKGROUND).pack(anchor="w", pady=(6, 20))

        toolbar = tk.Frame(header, bg=BACKGROUND)
        toolbar.pack(fill="x")
        search_border = tk.Frame(toolbar, bg=SURFACE, highlightthickness=1, highlightbackground=BORDER)
        search_border.pack(side="left", fill="x", expand=True, padx=(0, 12))
        tk.Label(search_border, text="⌕", font=(FONT, 20), fg=SECONDARY, bg=SURFACE).pack(side="left", padx=(12, 6))
        self.search_entry = tk.Entry(search_border, textvariable=self.search_var, font=(FONT, 10),
                                     bg=SURFACE, fg=TEXT, insertbackground=ACCENT, relief="flat",
                                     highlightthickness=0, selectbackground="#5A4A20")
        self.search_entry.pack(side="left", fill="both", expand=True, ipady=9, padx=(0, 10))
        self.search_placeholder = tk.Label(self.search_entry, text="搜索视频标题、作者或文件名", fg=SECONDARY,
                                          bg=SURFACE, font=(FONT, 10), cursor="xterm")
        self.search_placeholder.place(x=0, rely=0.5, anchor="w")
        self.search_placeholder.bind("<Button-1>", lambda _event: self.search_entry.focus_set())
        self.search_entry.bind("<FocusIn>", lambda _event: self._placeholder())
        self.search_entry.bind("<FocusOut>", lambda _event: self._placeholder())
        self.sort_menu = ttk.Combobox(toolbar, state="readonly", textvariable=self.sort_var,
                                     values=("最近下载", "标题 A-Z", "文件大小"), width=12, style="Shelf.TCombobox")
        self.sort_menu.pack(side="left", ipady=5, padx=(0, 10))
        self.sort_menu.bind("<<ComboboxSelected>>", lambda _event: self._apply_filter())
        self.refresh_action = self._button(toolbar, "刷新", self.refresh)
        self.refresh_action.pack(side="left")
        self.collections = tk.Frame(header, bg=BACKGROUND)
        self.collections.pack(fill="x", pady=(18, 0))
        self._build_collections()

        notice = tk.Frame(self, bg=BACKGROUND, padx=28)
        notice.pack(fill="x")
        tk.Label(notice, textvariable=self.notice_var, fg=ACCENT, bg=BACKGROUND,
                 font=(FONT, 9), anchor="w", wraplength=800).pack(fill="x")

        viewport = tk.Frame(self, bg=BACKGROUND)
        viewport.pack(fill="both", expand=True, padx=(28, 12), pady=(8, 0))
        viewport.rowconfigure(0, weight=1)
        viewport.columnconfigure(0, weight=1)
        self.canvas = tk.Canvas(viewport, bg=BACKGROUND, highlightthickness=0, yscrollincrement=24)
        self.canvas.grid(row=0, column=0, sticky="nsew")
        scrollbar = ttk.Scrollbar(viewport, orient="vertical", command=self.canvas.yview, style="Shelf.Vertical.TScrollbar")
        scrollbar.grid(row=0, column=1, sticky="ns")
        self.canvas.configure(yscrollcommand=scrollbar.set)
        self.grid_frame = tk.Frame(self.canvas, bg=BACKGROUND)
        self._window = self.canvas.create_window((0, 0), window=self.grid_frame, anchor="nw")
        self.grid_frame.bind("<Configure>", lambda _event: self.canvas.configure(scrollregion=self.canvas.bbox("all")))
        self.canvas.bind("<Configure>", self._viewport_changed)
        self.empty_frame = tk.Frame(self.grid_frame, bg=BACKGROUND)
        tk.Label(self.empty_frame, text="▧", font=(FONT, 46), fg="#454955", bg=BACKGROUND).pack(pady=(40, 14))
        self.empty_title = tk.Label(self.empty_frame, text="还没有视频", font=(FONT, 18, "bold"), fg=TEXT, bg=BACKGROUND)
        self.empty_title.pack()
        self.empty_hint = tk.Label(self.empty_frame, text="下载一个视频，或选择已经保存视频的文件夹。", font=(FONT, 10),
                                   fg=SECONDARY, bg=BACKGROUND, wraplength=500, justify="center")
        self.empty_hint.pack(pady=(9, 20))
        self.empty_action = self._button(self.empty_frame, "去下载第一个视频", self.on_download, primary=True)
        self.empty_action.pack(pady=(0, 50))
        self.more_button = self._button(self.grid_frame, "加载更多视频", self._load_more)
        footer = tk.Frame(self, bg=BACKGROUND, padx=28, pady=12)
        footer.pack(fill="x")
        tk.Label(footer, textvariable=self.count_var, bg=BACKGROUND, fg=SECONDARY, font=(FONT, 9)).pack(side="left")
        tk.Label(footer, text="点击封面播放  ·  ☆ 标记收藏", bg=BACKGROUND, fg=SECONDARY,
                 font=(FONT, 9)).pack(side="right")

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
        choices = [("全部", None)]
        if any(not entry.collection for entry in self.entries):
            choices.append(("根目录", ""))
        choices.extend((compact_title(name, 13), name) for name in sorted({entry.collection for entry in self.entries if entry.collection}))
        if self._collection is not None and self._collection not in {value for _, value in choices}:
            self._collection = None
        for index, (label, value) in enumerate(choices):
            button = tk.Button(self.collections, text=("▱  " if value is not None else "") + label,
                               command=lambda current=value: self._select_collection(current),
                               font=(FONT, 10, "bold" if value == self._collection else "normal"),
                               fg=ACCENT if value == self._collection else SECONDARY,
                               bg="#302A1A" if value == self._collection else BACKGROUND,
                               activebackground=SURFACE_HOVER, activeforeground=TEXT,
                               relief="flat", borderwidth=0, padx=12, pady=6, cursor="hand2")
            button.grid(row=index // 6, column=index % 6, sticky="w", padx=(0, 6), pady=(0, 5))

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
                           + ("  ·  正在生成封面…" if self._pending else "  ·  保存在本机"))
        self.canvas.yview_moveto(0)

    def _viewport_changed(self, event):
        self.canvas.itemconfigure(self._window, width=event.width)
        if self._layout_after:
            self.after_cancel(self._layout_after)
        self._layout_after = self.after(100, self._render)

    def _render(self):
        if self._layout_after is not None:
            self.after_cancel(self._layout_after)
        self._layout_after = None
        if self._closed:
            return
        width = max(400, self.canvas.winfo_width() - 14)
        columns = max(2, min(6, (width + 18) // 222))
        card_width = max(170, (width - (columns - 1) * 16) // columns)
        self._columns, self._card_width = columns, card_width
        for key, (canvas, _, _) in self._cards.items():
            canvas.master.destroy()
        self._cards.clear()
        self._photos.clear()
        self.empty_frame.grid_forget()
        self.more_button.grid_forget()
        for column in range(6):
            self.grid_frame.columnconfigure(column, weight=0)
        if not self.filtered:
            self.empty_frame.grid(row=0, column=0, columnspan=columns, sticky="nsew")
            self.grid_frame.columnconfigure(0, weight=1)
            if self.entries:
                self.empty_title.configure(text="没有找到匹配的视频")
                self.empty_hint.configure(text="试试其他关键词、文件夹，或取消收藏筛选。")
                self.empty_action.configure(text="查看全部视频", command=self.clear_filters)
            else:
                self.empty_title.configure(text="还没有视频")
                self.empty_hint.configure(text="下载一个视频，或选择已经保存视频的文件夹。")
                self.empty_action.configure(text="去下载第一个视频", command=self.on_download)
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
        height = round(width * 1.28)
        card = tk.Frame(self.grid_frame, bg=SURFACE, highlightthickness=1, highlightbackground="#25272F")
        card.grid(row=row, column=column, sticky="nw", padx=(0, 16 if column < self._columns - 1 else 0), pady=(0, 18))
        cover = tk.Canvas(card, width=width, height=height, bg="#242731", highlightthickness=0, cursor="hand2")
        cover.pack()
        cover.bind("<Button-1>", lambda _event, item=entry: self.play(item))
        cover.bind("<Return>", lambda _event, item=entry: self.play(item))
        favorite = tk.Button(card, text="★" if entry.favorite else "☆", command=lambda item=entry: self.toggle_favorite(item),
                             font=(FONT, 16), fg=ACCENT if entry.favorite else "#FFFFFF", bg="#25262D",
                             activebackground="#45402B", activeforeground=ACCENT, relief="flat", borderwidth=0,
                             cursor="hand2", padx=6, pady=0, takefocus=True)
        favorite.place(relx=1.0, x=-9, y=8, anchor="ne")
        text_area = tk.Frame(card, bg=SURFACE, width=width, height=70)
        text_area.pack(fill="x")
        text_area.pack_propagate(False)
        title = tk.Label(text_area, text=compact_title(entry.title, 31), font=(FONT, 10, "bold"), fg=TEXT,
                         bg=SURFACE, wraplength=width - 20, justify="left", anchor="nw", cursor="hand2")
        title.place(x=10, y=9, width=width - 20, height=37)
        title.bind("<Button-1>", lambda _event, item=entry: self.play(item))
        detail = entry.author or entry.collection or "本地视频"
        tk.Label(text_area, text=compact_title(detail, 20), fg=SECONDARY, bg=SURFACE,
                 font=(FONT, 9), anchor="w").place(x=10, y=46, width=width - 45, height=18)
        menu = tk.Button(text_area, text="⋯", font=(FONT, 13), bg=SURFACE, fg=SECONDARY,
                         activebackground=SURFACE_HOVER, activeforeground=TEXT, relief="flat", borderwidth=0,
                         cursor="hand2", command=lambda item=entry: self._item_menu(item))
        menu.place(x=width - 31, y=41, width=26, height=24)
        self._cards[key] = (cover, favorite, entry)
        self._paint_cover(key, self._cover_paths.get(key))
        if key not in self._cover_paths and key not in self._requested:
            self._requested.add(key)
            self._submit("thumbnail", {"entry": entry}, priority=5)

    def _paint_cover(self, key: str, path: Path | None):
        card = self._cards.get(key)
        if card is None or self._closed:
            return
        cover, _, entry = card
        width, height = int(cover["width"]), int(cover["height"])
        cover.delete("all")
        if path:
            try:
                with Image.open(path) as source:
                    image = ImageOps.fit(source.convert("RGB"), (width, height), method=Image.Resampling.LANCZOS).convert("RGBA")
                overlay = Image.new("RGBA", image.size)
                draw = ImageDraw.Draw(overlay)
                for y in range(max(0, height - 90), height):
                    draw.line((0, y, width, y), fill=(0, 0, 0, int(150 * (y - height + 90) / 90)))
                image = Image.alpha_composite(image, overlay)
                photo = ImageTk.PhotoImage(image, master=self)
                self._photos[key] = photo
                cover.create_image(0, 0, image=photo, anchor="nw")
            except (OSError, ValueError):
                path = None
        if not path:
            cover.create_rectangle(0, 0, width, height, fill="#272A33", outline="")
            cover.create_text(width / 2, height / 2 - 15, text="▷", font=(FONT, 40), fill="#686C7B")
            cover.create_text(width / 2, height / 2 + 38,
                              text="封面生成中" if key in self._requested else "暂无封面 · 点击播放",
                              font=(FONT, 9), fill="#9296A5")
        cover.create_text(12, height - 16, text="▶", font=(FONT, 11), fill="white", anchor="w")
        duration = duration_label(entry.duration)
        if duration:
            cover.create_text(width - 10, height - 16, text=duration, font=(FONT, 9, "bold"), fill="white", anchor="e")

    def _item_menu(self, entry):
        menu = tk.Menu(self, tearoff=False, bg=SURFACE, fg=TEXT, activebackground="#3C3A2C", activeforeground=ACCENT,
                       font=(FONT, 10))
        menu.add_command(label="播放视频", command=lambda: self.play(entry))
        menu.add_command(label="取消收藏" if entry.favorite else "标记收藏", command=lambda: self.toggle_favorite(entry))
        menu.add_command(label="打开所在文件夹", command=lambda: self.open_location(entry))
        menu.add_command(label="复制文件路径", command=lambda: self.copy_path(entry))
        try:
            menu.tk_popup(self.winfo_pointerx(), self.winfo_pointery())
        finally:
            menu.grab_release()

    def play(self, entry):
        import os
        try:
            if not entry.path.is_file():
                raise FileNotFoundError()
            os.startfile(str(entry.path))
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
        if self._notice_after:
            self.after_cancel(self._notice_after)
        self._notice_after = self.after(6000, lambda: self.notice_var.set(""))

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
            self.count_var.set(f"{len(self.filtered)} 个视频" + (f" / 共 {len(self.entries)} 个" if len(self.filtered) != len(self.entries) else "") + "  ·  保存在本机")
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
        self._stop.set()
        self._scan_cancel.set()
        for token in (self._poll_after, self._layout_after, self._filter_after, self._notice_after):
            if token:
                try:
                    self.after_cancel(token)
                except tk.TclError:
                    pass
        self._poll_after = self._layout_after = self._filter_after = self._notice_after = None

    def _on_destroy(self, event):
        if event.widget is self:
            self.close()
