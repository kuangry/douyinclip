"""抖音视频提取的中文 Tkinter 桌面界面。

网络操作全部由工作线程交给 douyin_core；工作线程只向消息队列写入事件。
"""
from __future__ import annotations

import argparse
import json
import math
import os
from pathlib import Path
import queue
import re
import sys
import tempfile
import threading
import time
import tkinter as tk
from tkinter import filedialog, ttk
from typing import Any

from douyin_core import (
    Cancelled,
    ExtractionError,
    Extractor,
    VideoInfo,
    default_download_dir,
)

from gallery import GalleryView
from video_library import VideoLibrary


BG = "#F2F5F7"
CARD = "#FFFFFF"
INK = "#20343D"
MUTED = "#72828C"
TEAL = "#126A70"
TEAL_DARK = "#0C5358"
LINE = "#DFE7EB"
ERROR = "#B43D3D"
GREEN = "#19744F"
FONT = "Microsoft YaHei UI"
CACHE_TTL_SECONDS = 120.0


def _safe_message(value: object, limit: int = 440) -> str:
    """状态中不展示凭据或带签名的网络地址，也不将其写入日志。"""
    text = str(value).replace("\x00", "").strip()
    text = re.sub(r"https?://[^\s<>\"']+", "[链接已隐藏]", text, flags=re.I)
    text = re.sub(
        r"\b(?:set-cookie|cookie|authorization)\b\s*[:=]\s*[^\r\n]+",
        "[凭据已隐藏]",
        text,
        flags=re.I,
    )
    text = re.sub(
        r"\b(?:[\w-]*token|sessionid(?:_ss)?|sid_guard|ttwid|odin_tt|"
        r"passport_csrf_token|csrf_session_id|signature|x-bogus)\s*[:=]\s*[^\s,;]+",
        "[凭据已隐藏]",
        text,
        flags=re.I,
    )
    text = re.sub(r"[\r\n\t ]+", " ", text)
    return text if len(text) <= limit else text[: limit - 1] + "…"


def _friendly_error(error: BaseException) -> str:
    message = _safe_message(error) or "操作未完成，请稍后重试。"
    lowered = message.casefold()
    if any(word in lowered for word in ("登录", "未登陆", "验证", "captcha", "verify", "login", "sign in", "fresh cookies")):
        return (
            "平台要求登录或验证。请在浏览器中完成登录/验证后，"
            "展开“高级选项”选择有效的 Netscape cookies.txt，再重试。"
            " " + message
        )[:600]
    return message


def _format_duration(seconds: float) -> str:
    try:
        number = float(seconds)
        if not math.isfinite(number) or number <= 0:
            return "未提供"
        total = int(number + 0.5)
    except (ValueError, TypeError, OverflowError):
        return "未提供"
    hours, remainder = divmod(total, 3600)
    minutes, secs = divmod(remainder, 60)
    return f"{hours:02}:{minutes:02}:{secs:02}" if hours else f"{minutes:02}:{secs:02}"


def _format_bytes(value: float) -> str:
    try:
        number = max(0.0, float(value))
        if not math.isfinite(number):
            number = 0.0
    except (ValueError, TypeError, OverflowError):
        number = 0.0
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if number < 1024 or unit == "TB":
            return f"{number:.0f} {unit}" if unit == "B" else f"{number:.1f} {unit}"
        number /= 1024
    return "0 B"


def _settings_path() -> Path:
    local = os.environ.get("LOCALAPPDATA")
    base = Path(local) if local else Path.home() / "AppData" / "Local"
    return base / "DouyinClip" / "settings.json"


def _read_settings() -> dict[str, str]:
    try:
        path = _settings_path()
        if path.stat().st_size > 65536:
            return {}
        data = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            return {}
        return {
            key: value.strip()
            for key in ("download_dir", "cookie_file")
            if isinstance(value := data.get(key), str) and len(value) <= 8192
        }
    except (OSError, ValueError, TypeError, UnicodeError):
        return {}


def _write_settings(download_dir: str, cookie_file: str) -> bool:
    temporary: Path | None = None
    try:
        path = _settings_path()
        path.parent.mkdir(parents=True, exist_ok=True)
        temporary = path.with_name(f"settings.{os.getpid()}.tmp")
        temporary.write_text(
            json.dumps(
                {"download_dir": download_dir, "cookie_file": cookie_file},
                ensure_ascii=False,
                indent=2,
            ),
            encoding="utf-8",
        )
        temporary.replace(path)
        return True
    except (OSError, ValueError, TypeError):
        return False
    finally:
        if temporary is not None:
            try:
                temporary.unlink(missing_ok=True)
            except OSError:
                pass


class DouyinClipApp:
    def __init__(self, root: tk.Tk, *, persist_settings: bool = True, library_dir: Path | None = None) -> None:
        self.root = root
        self._persist_settings = persist_settings
        self._messages: queue.Queue[dict[str, Any]] = queue.Queue()
        self._worker: threading.Thread | None = None
        self._extractor: Extractor | None = None
        self._cancel_event: threading.Event | None = None
        self._busy = False
        self._closing = False
        self._job = 0
        self._poll_after: str | None = None
        self._settings_after: str | None = None
        self._info: VideoInfo | None = None
        self._cache_key: tuple[str, str] | None = None
        self._cache_time = 0.0
        self._last_download: Path | None = None
        self._last_input = ""
        self._advanced_open = False
        self._progress_mode = "determinate"
        self._page = "library"
        self._library_after: str | None = None
        self._temporary_library = tempfile.TemporaryDirectory(prefix="douyinclip-library-") if not persist_settings and library_dir is None else None
        data_dir = Path(self._temporary_library.name) if self._temporary_library else library_dir
        self.library = VideoLibrary(data_dir=data_dir)

        settings = _read_settings()
        try:
            initial_dir = str(default_download_dir())
        except (OSError, RuntimeError):
            initial_dir = str(Path.home() / "Downloads" / "DouyinClip")
        self.folder_var = tk.StringVar(root, settings.get("download_dir") or initial_dir)
        self.cookie_var = tk.StringVar(root, settings.get("cookie_file", ""))
        self.title_var = tk.StringVar(root, "视频标题将在解析后显示")
        self.status_var = tk.StringVar(root, "准备就绪，粘贴分享内容即可开始。")
        self.progress_var = tk.StringVar(root, "尚未开始")
        self.author_var = tk.StringVar(root, "—")
        self.duration_var = tk.StringVar(root, "—")
        self.resolution_var = tk.StringVar(root, "—")
        self.source_var = tk.StringVar(root, "—")

        self.root.title("抖音视频提取")
        try:
            resource_dir = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
            icon = resource_dir / "assets" / "app.ico"
            if icon.is_file():
                self.root.iconbitmap(str(icon))
        except (OSError, tk.TclError):
            pass
        self.root.geometry("1180x820")
        self.root.minsize(900, 650)
        self.root.configure(background=BG)
        self.root.protocol("WM_DELETE_WINDOW", self.close)
        self.root.bind("<Map>", lambda event: _style_windows_titlebar(self.root.winfo_id())
                       if event.widget is self.root else None, add="+")
        self._configure_styles()
        self._build_ui()
        self.cookie_var.trace_add("write", self._cookie_changed)
        self.folder_var.trace_add("write", self._folder_changed)
        self.root.bind("<Control-Return>", lambda _event: self.start_download())
        self.root.bind("<Control-f>", self._focus_library_search)
        self.root.bind("<F5>", lambda _event: self.gallery.refresh())
        self.show_page("library")
        self._library_after = self.root.after(100, self._refresh_library)


    def _configure_styles(self) -> None:
        style = ttk.Style(self.root)
        style.theme_use("clam")
        style.configure(".", font=(FONT, 10))
        style.configure("Page.TFrame", background=BG)
        style.configure("Card.TFrame", background=CARD)
        style.configure("Page.TLabel", background=BG, foreground=MUTED, font=(FONT, 9))
        style.configure("Title.TLabel", background=BG, foreground=INK, font=(FONT, 22, "bold"))
        style.configure("Subtitle.TLabel", background=BG, foreground=MUTED, font=(FONT, 10))
        style.configure("Card.TLabel", background=CARD, foreground=INK, font=(FONT, 10))
        style.configure("CardTitle.TLabel", background=CARD, foreground=INK, font=(FONT, 11, "bold"))
        style.configure("Hint.TLabel", background=CARD, foreground=MUTED, font=(FONT, 9))
        style.configure("Meta.TLabel", background=CARD, foreground=INK, font=(FONT, 10))
        style.configure("State.TLabel", background=CARD, foreground=MUTED, font=(FONT, 9))
        style.configure("TButton", font=(FONT, 10), padding=(12, 7), background=CARD,
                        foreground=INK, bordercolor=LINE, focuscolor=TEAL, relief="flat")
        style.map("TButton", background=[("active", "#EDF4F5"), ("disabled", "#F1F3F4")],
                  foreground=[("disabled", "#A3ADB3")], bordercolor=[("active", "#B5CFD2")])
        style.configure("Primary.TButton", font=(FONT, 11, "bold"), padding=(24, 10),
                        background=TEAL, foreground=CARD, bordercolor=TEAL, focuscolor="#8AC0C3")
        style.map("Primary.TButton", background=[("disabled", "#9BBABF"), ("active", TEAL_DARK)],
                  foreground=[("disabled", "#F6F9FA")], bordercolor=[("active", TEAL_DARK)])
        style.configure("Small.TButton", padding=(10, 4), font=(FONT, 9))
        style.configure("Link.TButton", padding=(2, 5), background=BG, foreground=TEAL,
                        borderwidth=0, bordercolor=BG, focuscolor=BG)
        style.map("Link.TButton", background=[("active", BG)], foreground=[("active", TEAL_DARK)])
        style.configure("TEntry", padding=(8, 7), fieldbackground="#FAFCFD", foreground=INK,
                        bordercolor=LINE, lightcolor=LINE, darkcolor=LINE, insertcolor=INK)
        style.map("TEntry", bordercolor=[("focus", TEAL)],
                  fieldbackground=[("disabled", "#F2F5F6")])
        style.configure("Download.Horizontal.TProgressbar", background=TEAL,
                        troughcolor="#E8EFF1", borderwidth=0, thickness=6)
        style.configure("Shelf.TCombobox", fieldbackground="#1B1D23", foreground="#F4F4F5",
                        background="#242730", arrowcolor="#F5CF54", bordercolor="#30323B", padding=(8, 7))
        style.map("Shelf.TCombobox", fieldbackground=[("readonly", "#1B1D23")],
                  foreground=[("readonly", "#F4F4F5")], selectbackground=[("readonly", "#1B1D23")],
                  selectforeground=[("readonly", "#F4F4F5")])
        style.configure("Shelf.Vertical.TScrollbar", background="#343740", troughcolor="#111216",
                        bordercolor="#111216", arrowcolor="#8B8E9B", arrowsize=11)
        style.configure("Vertical.TScrollbar", background="#D8E1E5", troughcolor=BG,
                        bordercolor=BG, arrowcolor=MUTED, arrowsize=11)

    def _build_ui(self) -> None:
        shell = tk.Frame(self.root, bg="#111216")
        shell.pack(fill="both", expand=True)
        shell.rowconfigure(0, weight=1)
        shell.columnconfigure(1, weight=1)
        sidebar = tk.Frame(shell, bg="#191A20", width=186)
        sidebar.grid(row=0, column=0, sticky="ns")
        sidebar.grid_propagate(False)
        sidebar.columnconfigure(0, weight=1)
        sidebar.rowconfigure(5, weight=1)
        brand = tk.Frame(sidebar, bg="#191A20", padx=20, pady=26)
        brand.grid(row=0, column=0, sticky="ew")
        tk.Label(brand, text="▣", fg="#F5CF54", bg="#191A20", font=(FONT, 25, "bold")).pack(anchor="w")
        tk.Label(brand, text="DouyinClip", fg="#F4F4F5", bg="#191A20", font=(FONT, 17, "bold")).pack(anchor="w", pady=(6, 0))
        tk.Label(brand, text="你的视频收藏夹", fg="#8B8E9B", bg="#191A20", font=(FONT, 9)).pack(anchor="w", pady=(4, 0))
        self._nav_buttons = {}
        for row, key, text, callback in (
            (1, "library", "▦   我的视频", lambda: self.show_page("library")),
            (2, "favorites", "☆   我的收藏", lambda: self.show_page("favorites")),
            (3, "download", "↓   下载视频", lambda: self.show_page("download")),
        ):
            button = tk.Button(sidebar, text=text, command=callback, anchor="w", padx=17, pady=13,
                               font=(FONT, 11), bg="#191A20", fg="#A7A9B2", activebackground="#303039",
                               activeforeground="#F5CF54", relief="flat", borderwidth=0, cursor="hand2")
            button.grid(row=row, column=0, sticky="ew", padx=12, pady=3)
            self._nav_buttons[key] = button
        task_area = tk.Frame(sidebar, bg="#191A20", padx=21, pady=23)
        task_area.grid(row=4, column=0, sticky="ew")
        tk.Label(task_area, text="下载动态", bg="#191A20", fg="#737783", font=(FONT, 9)).pack(anchor="w")
        tk.Label(task_area, textvariable=self.status_var, wraplength=142, justify="left", bg="#191A20",
                 fg="#A7A9B2", font=(FONT, 9)).pack(anchor="w", pady=(8, 0))
        bottom = tk.Frame(sidebar, bg="#191A20", padx=21, pady=20)
        bottom.grid(row=6, column=0, sticky="ew")
        tk.Label(bottom, text="视频目录", fg="#737783", bg="#191A20", font=(FONT, 9)).pack(anchor="w")
        tk.Label(bottom, textvariable=self.folder_var, fg="#A7A9B2", bg="#191A20", font=(FONT, 9),
                 wraplength=145, justify="left").pack(anchor="w", pady=(7, 9))
        tk.Button(bottom, text="打开目录  ↗", command=self.open_folder, font=(FONT, 9), fg="#F5CF54",
                  bg="#191A20", activebackground="#303039", activeforeground="#F5CF54", relief="flat",
                  borderwidth=0, cursor="hand2", padx=0, anchor="w").pack(anchor="w")
        tk.Label(bottom, text="v1.1.1  ·  本地保存", fg="#656975", bg="#191A20", font=(FONT, 8)).pack(anchor="w", pady=(20, 0))
        self._pages = tk.Frame(shell, bg="#111216")
        self._pages.grid(row=0, column=1, sticky="nsew")
        self._pages.rowconfigure(0, weight=1)
        self._pages.columnconfigure(0, weight=1)
        self.download_page = ttk.Frame(self._pages, style="Page.TFrame")
        self.download_page.grid(row=0, column=0, sticky="nsew")
        self._build_download_ui()
        self.gallery = GalleryView(self._pages, library=self.library, folder_var=self.folder_var,
                                   on_download=lambda: self.show_page("download"),
                                   on_choose_folder=self.choose_folder, on_open_folder=self.open_folder,
                                   on_browse=lambda: self.show_page("library"))
        self.gallery.grid(row=0, column=0, sticky="nsew")

    def show_page(self, page: str) -> None:
        self._page = page
        if page == "download":
            self.download_page.tkraise()
        else:
            self.gallery.set_favorites(page == "favorites")
            self.gallery.tkraise()
        for key, button in self._nav_buttons.items():
            button.configure(bg="#343022" if key == page else "#191A20",
                             fg="#F5CF54" if key == page else "#A7A9B2")

    def _focus_library_search(self, _event=None):
        self.show_page("library")
        self.gallery.search_entry.focus_set()
        return "break"

    def _refresh_library(self):
        self._library_after = None
        if not self._closing:
            self.gallery.refresh()

    def _build_download_ui(self) -> None:
        viewport = ttk.Frame(self.download_page, style="Page.TFrame")
        viewport.pack(fill="both", expand=True)
        viewport.rowconfigure(0, weight=1)
        viewport.columnconfigure(0, weight=1)
        self.canvas = tk.Canvas(viewport, background=BG, highlightthickness=0, yscrollincrement=22)
        self.canvas.grid(row=0, column=0, sticky="nsew")
        scrollbar = ttk.Scrollbar(viewport, orient="vertical", command=self.canvas.yview)
        scrollbar.grid(row=0, column=1, sticky="ns")
        self.canvas.configure(yscrollcommand=scrollbar.set)
        self.content = ttk.Frame(self.canvas, padding=(24, 18, 24, 16), style="Page.TFrame")
        self.content.columnconfigure(0, weight=1)
        self._content_window = self.canvas.create_window((0, 0), window=self.content, anchor="nw")
        self.content.bind("<Configure>", self._content_resized)
        self.canvas.bind("<Configure>", self._viewport_resized)
        self.root.bind_all("<MouseWheel>", self._mousewheel, add="+")

        header = ttk.Frame(self.content, style="Page.TFrame")
        header.grid(row=0, column=0, sticky="ew", pady=(0, 16))
        ttk.Label(header, text="抖音视频提取", style="Title.TLabel").pack(anchor="w")
        ttk.Label(header, text="粘贴分享文字，保存视频到电脑", style="Subtitle.TLabel").pack(anchor="w", pady=(3, 0))

        input_card = self._card(1)
        input_card.columnconfigure(0, weight=1)
        input_header = ttk.Frame(input_card, style="Card.TFrame")
        input_header.grid(row=0, column=0, sticky="ew", pady=(0, 8))
        ttk.Label(input_header, text="分享内容", style="CardTitle.TLabel").pack(side="left")
        self.clear_button = ttk.Button(input_header, text="清空", style="Small.TButton", command=self.clear_input)
        self.clear_button.pack(side="right")
        self.paste_button = ttk.Button(input_header, text="粘贴", style="Small.TButton", command=self.paste_input)
        self.paste_button.pack(side="right", padx=(0, 6))

        text_border = tk.Frame(input_card, background="#F8FAFB", highlightbackground=LINE,
                               highlightcolor=TEAL, highlightthickness=1)
        text_border.grid(row=1, column=0, sticky="ew")
        text_border.columnconfigure(0, weight=1)
        self.share_text = tk.Text(
            text_border, height=3, wrap="word", font=(FONT, 10), foreground=INK,
            background="#F8FAFB", insertbackground=TEAL, selectbackground="#CCE5E6",
            relief="flat", borderwidth=0, padx=10, pady=8, undo=True,
        )
        self.share_text.grid(row=0, column=0, sticky="nsew")
        text_scroll = ttk.Scrollbar(text_border, orient="vertical", command=self.share_text.yview)
        text_scroll.grid(row=0, column=1, sticky="ns")
        self.share_text.configure(yscrollcommand=text_scroll.set)
        self.placeholder = tk.Label(
            text_border, text="在这里粘贴抖音分享文字或视频链接…", font=(FONT, 10),
            foreground="#97A3AA", background="#F8FAFB", cursor="xterm", anchor="w",
        )
        self.placeholder.place(x=11, y=9)
        self.placeholder.bind("<Button-1>", lambda _event: self.share_text.focus_set())
        self.share_text.bind("<<Modified>>", self._input_changed)
        self.share_text.bind("<FocusIn>", lambda _event: self._update_placeholder())
        self.share_text.bind("<FocusOut>", lambda _event: self._update_placeholder())
        ttk.Label(input_card, text="每次支持一个视频 · 可直接粘贴完整分享文案", style="Hint.TLabel").grid(
            row=2, column=0, sticky="w", pady=(6, 10)
        )

        directory = ttk.Frame(input_card, style="Card.TFrame")
        directory.grid(row=3, column=0, sticky="ew")
        directory.columnconfigure(1, weight=1)
        ttk.Label(directory, text="保存目录", style="Card.TLabel").grid(row=0, column=0, padx=(0, 12))
        self.folder_entry = ttk.Entry(directory, textvariable=self.folder_var, font=(FONT, 10))
        self.folder_entry.grid(row=0, column=1, sticky="ew")
        self.folder_button = ttk.Button(directory, text="选择", command=self.choose_folder)
        self.folder_button.grid(row=0, column=2, padx=(8, 6))
        self.open_folder_button = ttk.Button(directory, text="打开目录", command=self.open_folder)
        self.open_folder_button.grid(row=0, column=3)

        actions = ttk.Frame(self.content, style="Page.TFrame")
        actions.grid(row=2, column=0, sticky="ew", pady=(0, 12))
        self.download_button = ttk.Button(actions, text="解析并下载", style="Primary.TButton", command=self.start_download)
        self.download_button.pack(side="left")
        self.resolve_button = ttk.Button(actions, text="仅解析", command=self.start_resolve)
        self.resolve_button.pack(side="left", padx=(10, 8))
        self.cancel_button = ttk.Button(actions, text="取消", command=self.cancel, state="disabled")
        self.cancel_button.pack(side="left")
        ttk.Label(actions, text="Ctrl + Enter 开始", style="Page.TLabel").pack(side="right")

        result = self._card(3)
        result.columnconfigure(0, weight=1)
        result_header = ttk.Frame(result, style="Card.TFrame")
        result_header.grid(row=0, column=0, sticky="ew", pady=(0, 8))
        ttk.Label(result_header, text="视频信息", style="CardTitle.TLabel").pack(side="left")
        self.state_label = ttk.Label(result_header, text="等待解析", style="State.TLabel")
        self.state_label.pack(side="left", padx=(12, 0))
        self.open_video_button = ttk.Button(result_header, text="打开视频", style="Small.TButton",
                                            command=self.open_video, state="disabled")
        self.open_video_button.pack(side="right")
        self.video_title = ttk.Label(result, textvariable=self.title_var, style="Card.TLabel", foreground=MUTED,
                                    wraplength=720, justify="left")
        self.video_title.grid(row=1, column=0, sticky="ew", pady=(0, 10))
        metadata = ttk.Frame(result, style="Card.TFrame")
        metadata.grid(row=2, column=0, sticky="ew", pady=(0, 12))
        self._metadata_labels: list[ttk.Label] = []
        for column, (label, variable) in enumerate((
            ("作者", self.author_var), ("时长", self.duration_var),
            ("分辨率", self.resolution_var), ("来源", self.source_var),
        )):
            metadata.columnconfigure(column, weight=1, uniform="meta")
            cell = ttk.Frame(metadata, style="Card.TFrame")
            cell.grid(row=0, column=column, sticky="nsew", padx=(0, 8) if column < 3 else (0, 0))
            ttk.Label(cell, text=label, style="Hint.TLabel").pack(anchor="w")
            value_label = ttk.Label(cell, textvariable=variable, style="Meta.TLabel", wraplength=160, justify="left")
            value_label.pack(anchor="w", pady=(2, 0))
            self._metadata_labels.append(value_label)
        self.progress = ttk.Progressbar(result, style="Download.Horizontal.TProgressbar", mode="determinate", maximum=100)
        self.progress.grid(row=3, column=0, sticky="ew")
        self.progress_label = ttk.Label(result, textvariable=self.progress_var, style="Hint.TLabel")
        self.progress_label.grid(row=4, column=0, sticky="e", pady=(5, 3))
        self.status_label = ttk.Label(result, textvariable=self.status_var, style="Card.TLabel",
                                      wraplength=720, justify="left", foreground=MUTED)
        self.status_label.grid(row=5, column=0, sticky="ew")

        self.advanced_area = ttk.Frame(self.content, style="Page.TFrame")
        self.advanced_area.grid(row=4, column=0, sticky="ew", pady=(0, 3))
        self.advanced_area.columnconfigure(0, weight=1)
        self.advanced_toggle = ttk.Button(self.advanced_area, text="▸ 高级选项 · 可选 Cookie 文件",
                                           style="Link.TButton", command=self.toggle_advanced)
        self.advanced_toggle.grid(row=0, column=0, sticky="w")
        self.advanced_panel = ttk.Frame(self.advanced_area, style="Card.TFrame", padding=(14, 10))
        self.advanced_panel.grid(row=1, column=0, sticky="ew", pady=(5, 8))
        self.advanced_panel.columnconfigure(0, weight=1)
        ttk.Label(self.advanced_panel, text="Netscape cookies.txt（可选）", style="Card.TLabel").grid(
            row=0, column=0, columnspan=3, sticky="w", pady=(0, 7)
        )
        self.cookie_entry = ttk.Entry(self.advanced_panel, textvariable=self.cookie_var, font=(FONT, 10))
        self.cookie_entry.grid(row=1, column=0, sticky="ew")
        self.cookie_button = ttk.Button(self.advanced_panel, text="选择文件", command=self.choose_cookie)
        self.cookie_button.grid(row=1, column=1, padx=(8, 6))
        self.cookie_clear_button = ttk.Button(self.advanced_panel, text="移除", command=lambda: self.cookie_var.set(""))
        self.cookie_clear_button.grid(row=1, column=2)
        self.cookie_hint = ttk.Label(
            self.advanced_panel, text="遇到登录或验证提示时可选择此文件。仅记住路径，不保存 Cookie 内容。",
            style="Hint.TLabel", wraplength=700, justify="left",
        )
        self.cookie_hint.grid(row=2, column=0, columnspan=3, sticky="ew", pady=(7, 0))
        self.advanced_panel.grid_remove()
        ttk.Label(self.content, text="请仅保存您有权使用的视频，尊重创作者版权。", style="Page.TLabel").grid(
            row=5, column=0, sticky="w", pady=(3, 0)
        )
        self._input_controls = (
            self.paste_button, self.clear_button, self.folder_entry, self.folder_button,
            self.cookie_entry, self.cookie_button, self.cookie_clear_button,
        )

    def _card(self, row: int) -> ttk.Frame:
        border = tk.Frame(self.content, background=CARD, highlightbackground=LINE, highlightthickness=1)
        border.grid(row=row, column=0, sticky="ew", pady=(0, 12))
        border.columnconfigure(0, weight=1)
        inner = ttk.Frame(border, style="Card.TFrame", padding=(16, 12))
        inner.grid(row=0, column=0, sticky="nsew")
        return inner

    def _content_resized(self, _event: tk.Event | None = None) -> None:
        if not self._closing:
            self.canvas.configure(scrollregion=self.canvas.bbox("all"))

    def _viewport_resized(self, event: tk.Event) -> None:
        self.canvas.itemconfigure(self._content_window, width=event.width)
        wrap = max(350, event.width - 86)
        self.video_title.configure(wraplength=wrap)
        self.status_label.configure(wraplength=wrap)
        self.cookie_hint.configure(wraplength=wrap - 12)
        for label in self._metadata_labels:
            label.configure(wraplength=max(105, (wrap - 24) // 4))

    def _mousewheel(self, event: tk.Event) -> str | None:
        if not self._closing and self._page != "download":
            return self.gallery.on_mousewheel(event)
        if self._closing or event.widget is self.share_text:
            return None
        if self.content.winfo_reqheight() > self.canvas.winfo_height():
            self.canvas.yview_scroll(-int(event.delta / 120), "units")
            return "break"
        return None

    def _update_placeholder(self) -> None:
        if self.share_text.get("1.0", "end-1c") or self.root.focus_get() is self.share_text:
            self.placeholder.place_forget()
        else:
            self.placeholder.place(x=11, y=9)

    def _input_changed(self, _event: tk.Event | None = None) -> None:
        if not self.share_text.edit_modified():
            return
        self.share_text.edit_modified(False)
        current = self.share_text.get("1.0", "end-1c")
        if current != self._last_input:
            self._last_input = current
            self._invalidate_cache()
        self._update_placeholder()

    def _cookie_changed(self, *_args: str) -> None:
        self._invalidate_cache()
        self._schedule_settings_save()

    def _folder_changed(self, *_args: str) -> None:
        self._schedule_settings_save()
        if self._library_after is not None:
            self.root.after_cancel(self._library_after)
        self._library_after = self.root.after(250, self._refresh_library)

    def _invalidate_cache(self) -> None:
        self._info = None
        self._cache_key = None
        self._cache_time = 0.0
        self._last_download = None
        self.open_video_button.configure(state="disabled")
        self.title_var.set("视频标题将在解析后显示")
        self.video_title.configure(foreground=MUTED)
        for variable in (self.author_var, self.duration_var, self.resolution_var, self.source_var):
            variable.set("—")
        if not self._busy:
            self._set_progress_mode("determinate")
            self.progress["value"] = 0
            self.progress_var.set("尚未开始")
            self._set_status("等待解析", "内容已更新，可以开始解析。", MUTED)

    def _schedule_settings_save(self) -> None:
        if not self._persist_settings or self._closing:
            return
        if self._settings_after is not None:
            self.root.after_cancel(self._settings_after)
        self._settings_after = self.root.after(600, self._save_settings)

    def _save_settings(self) -> None:
        if self._settings_after is not None:
            try:
                self.root.after_cancel(self._settings_after)
            except tk.TclError:
                pass
        self._settings_after = None
        if self._persist_settings:
            # 配置仅包含两个路径，绝不读取或复制 Cookie 文件内容。
            _write_settings(self.folder_var.get().strip(), self.cookie_var.get().strip())

    def paste_input(self) -> None:
        if self._busy:
            return
        try:
            text = self.root.clipboard_get()
        except tk.TclError:
            self._set_status("无法粘贴", "剪贴板中没有可用文字，请复制分享内容后重试。", ERROR)
            return
        self.share_text.delete("1.0", "end")
        self.share_text.insert("1.0", text)
        self.share_text.focus_set()
        self._input_changed()

    def clear_input(self) -> None:
        if not self._busy:
            self.share_text.delete("1.0", "end")
            self.share_text.focus_set()
            self._input_changed()

    def choose_folder(self) -> None:
        if self._busy:
            self.gallery.notify("正在下载，请完成或取消当前任务后再切换目录。")
            return
        selected = filedialog.askdirectory(parent=self.root, title="选择视频保存目录", mustexist=True)
        if selected:
            self.folder_var.set(selected)

    def choose_cookie(self) -> None:
        selected = filedialog.askopenfilename(
            parent=self.root, title="选择 Netscape 格式的 cookies.txt",
            filetypes=(("Cookie 文本文件", "*.txt"), ("所有文件", "*.*")),
        )
        if selected:
            self.cookie_var.set(selected)

    def toggle_advanced(self) -> None:
        self._advanced_open = not self._advanced_open
        if self._advanced_open:
            self.advanced_panel.grid()
            self.advanced_toggle.configure(text="▾ 高级选项 · 可选 Cookie 文件")
        else:
            self.advanced_panel.grid_remove()
            self.advanced_toggle.configure(text="▸ 高级选项 · 可选 Cookie 文件")

    def start_download(self) -> None:
        self.show_page("download")
        self._start(want_download=True)

    def start_resolve(self) -> None:
        self.show_page("download")
        self._start(want_download=False)

    def _start(self, *, want_download: bool) -> None:
        if self._busy or self._closing:
            return
        share = self.share_text.get("1.0", "end-1c").strip()
        if not share:
            self._set_status("请填写内容", "请先粘贴抖音分享文字或视频链接。", ERROR)
            self.share_text.focus_set()
            return
        folder = self.folder_var.get().strip()
        if want_download and not folder:
            self._set_status("请选择目录", "请填写或选择视频保存目录。", ERROR)
            self.folder_entry.focus_set()
            return
        cookie = self.cookie_var.get().strip()
        if cookie:
            cookie_path = Path(cookie).expanduser()
            try:
                if not cookie_path.is_file() or cookie_path.stat().st_size > 2 * 1024 * 1024:
                    raise ValueError
            except (OSError, ValueError):
                self._set_status("Cookie 文件无效", "Cookie 文件不存在或过大（上限 2 MB），请重新选择。", ERROR)
                return
        key = (share, cookie)
        cached_info = self._info if (
            want_download and self._cache_key == key
            and time.monotonic() - self._cache_time < CACHE_TTL_SECONDS
        ) else None
        cached_at = self._cache_time if cached_info is not None else 0.0
        self._job += 1
        job = self._job
        event = threading.Event()
        self._cancel_event = event
        self._last_download = None
        self._set_busy(True)
        self._set_progress_mode("indeterminate")
        self.progress["value"] = 0
        self.progress_var.set("正在准备…")
        self._set_status("处理中", "准备下载视频…" if cached_info and want_download else "正在解析分享内容…", TEAL)
        self._save_settings()
        self._worker = threading.Thread(
            target=self._run_job,
            args=(job, share, cookie, folder, key, cached_info, cached_at, want_download, event),
            daemon=False,
            name=f"DouyinClip-{job}",
        )
        try:
            self._worker.start()
            self._schedule_drain()
        except RuntimeError:
            self._finish("error", "无法启动后台任务，请关闭程序后重试。")

    def _run_job(
        self, job: int, share: str, cookie: str, folder: str,
        key: tuple[str, str], cached_info: VideoInfo | None, cached_at: float,
        want_download: bool, event: threading.Event,
    ) -> None:
        stage = "解析"
        last_progress = 0.0

        def emit(message: dict[str, Any]) -> None:
            nonlocal last_progress
            if not isinstance(message, dict):
                return
            kind = message.get("type")
            if kind == "status":
                self._messages.put({"job": job, "type": "status", "message": _safe_message(message.get("message", ""))})
            elif kind == "progress":
                now = time.monotonic()
                if now - last_progress < 0.08 and message.get("downloaded") != message.get("total"):
                    return
                last_progress = now
                self._messages.put({
                    "job": job, "type": "progress", "downloaded": message.get("downloaded", 0),
                    "total": message.get("total"), "speed": message.get("speed", 0),
                })

        try:
            extractor = Extractor(cookie_file=cookie or None, cancel_event=event, emit=emit)
            self._extractor = extractor
            if want_download and not event.is_set():
                self._messages.put({"job": job, "type": "phase", "message": "正在解析分享内容…"})
            if event.is_set():
                self._messages.put({"job": job, "type": "cancelled"})
                return
            info = cached_info if cached_info is not None else extractor.resolve(share)
            if event.is_set():
                self._messages.put({"job": job, "type": "cancelled"})
                return
            self._messages.put({
                "job": job, "type": "resolved", "info": info, "key": key,
                "resolved_at": cached_at if cached_info is not None else time.monotonic(),
            })
            if want_download:
                stage = "下载"
                self._messages.put({"job": job, "type": "phase", "message": "正在准备下载…"})
                path = extractor.download(info, Path(folder).expanduser())
                catalogued = False
                try:
                    # Commit library metadata from the download worker itself:
                    # closing the UI after publication must not lose the entry.
                    self.library.record_download(path, title=info.title, author=info.author,
                                                 duration=info.duration, video_id=info.video_id)
                    catalogued = True
                except (OSError, ValueError, TypeError):
                    pass
                self._messages.put({"job": job, "type": "downloaded", "path": Path(path),
                                    "catalogued": catalogued})
            else:
                self._messages.put({"job": job, "type": "resolved_only"})
        except Cancelled:
            self._messages.put({"job": job, "type": "cancelled"})
        except ExtractionError as error:
            self._messages.put({
                "job": job, "type": "cancelled" if event.is_set() else "error",
                "message": _friendly_error(error), "stage": stage,
            })
        except Exception as error:
            self._messages.put({
                "job": job, "type": "cancelled" if event.is_set() else "error",
                "message": "操作未完成：" + _friendly_error(error), "stage": stage,
            })

    def _schedule_drain(self) -> None:
        """Schedule queue polling from the Tk thread, only while work remains."""
        if self._closing or self._poll_after is not None:
            return
        self._poll_after = self.root.after(40, self._drain_messages)

    def _drain_messages(self) -> None:
        self._poll_after = None
        if self._closing:
            return
        for _ in range(160):
            try:
                message = self._messages.get_nowait()
            except queue.Empty:
                break
            if message.get("job") != self._job:
                continue
            try:
                self._handle_message(message)
            except (ValueError, TypeError, AttributeError, tk.TclError):
                self._finish("error", "无法显示返回的信息，请重新解析。")
        if self._busy or not self._messages.empty():
            self._schedule_drain()

    def _handle_message(self, message: dict[str, Any]) -> None:
        kind = message.get("type")
        cancelling = self._cancel_event is not None and self._cancel_event.is_set()
        if kind in ("status", "phase"):
            if not cancelling:
                self.status_var.set(_safe_message(message.get("message", "")))
        elif kind == "progress":
            if not cancelling:
                self._show_progress(message)
        elif kind == "resolved":
            current_key = (self.share_text.get("1.0", "end-1c").strip(), self.cookie_var.get().strip())
            if message["key"] == current_key:
                self._info = message["info"]
                self._cache_key = message["key"]
                self._cache_time = message["resolved_at"]
                self._show_info(self._info)
        elif kind == "resolved_only":
            if cancelling:
                self._finish("cancelled", "任务已取消，可以重新开始。")
            else:
                self._finish("resolved", "解析完成，可点击“解析并下载”保存视频。")
        elif kind == "downloaded":
            self._last_download = message["path"]
            if message.get("catalogued"):
                self.gallery.refresh()
                self.gallery.notify("下载完成，已加入视频库。点击封面即可播放。")
            else:
                info = self._info
                self.gallery.add_download(self._last_download,
                                          title=info.title if info else self._last_download.stem,
                                          author=info.author if info else "",
                                          duration=info.duration if info else 0,
                                          video_id=info.video_id if info else "")
            self._finish("downloaded", "已保存：" + _safe_message(self._last_download.name, 240))
            self.gallery.clear_filters()
        elif kind == "cancelled":
            self._finish("cancelled", "任务已取消，可以重新开始。")
        elif kind == "error":
            self._finish("error", message.get("message", "操作未完成，请重试。"), message.get("stage", "操作"))

    def _show_info(self, info: VideoInfo) -> None:
        self.title_var.set(_safe_message(info.title, 180) or "未提供视频标题")
        self.video_title.configure(foreground=INK)
        self.author_var.set(_safe_message(info.author, 36) or "未提供")
        self.duration_var.set(_format_duration(info.duration))
        self.resolution_var.set(f"{info.width} × {info.height}" if info.width > 0 and info.height > 0 else "未提供")
        self.source_var.set(_safe_message(info.source, 36) or "抖音")

    def _show_progress(self, message: dict[str, Any]) -> None:
        try:
            downloaded = max(0, int(message.get("downloaded") or 0))
            total = int(message["total"]) if message.get("total") is not None else 0
        except (ValueError, TypeError, OverflowError):
            return
        speed = _format_bytes(message.get("speed") or 0) + "/秒"
        if total > 0:
            self._set_progress_mode("determinate")
            self.progress["value"] = min(100.0, downloaded / total * 100)
            self.progress_var.set(f"{_format_bytes(downloaded)} / {_format_bytes(total)} · {speed}")
        else:
            self._set_progress_mode("indeterminate")
            self.progress_var.set(f"已下载 {_format_bytes(downloaded)} · {speed}")

    def _set_progress_mode(self, mode: str) -> None:
        if mode == self._progress_mode:
            return
        self.progress.stop()
        self.progress.configure(mode=mode, value=0)
        self._progress_mode = mode
        if mode == "indeterminate":
            self.progress.start(14)

    def _set_busy(self, busy: bool) -> None:
        self._busy = busy
        state = "disabled" if busy else "normal"
        for widget in self._input_controls:
            widget.configure(state=state)
        self.share_text.configure(state=state)
        self.download_button.configure(state=state)
        self.resolve_button.configure(state=state)
        self.cancel_button.configure(state="normal" if busy else "disabled")
        self.open_video_button.configure(state="normal" if self._last_download is not None and not busy else "disabled")

    def _set_status(self, badge: str, message: str, color: str) -> None:
        self.state_label.configure(text=badge, foreground=color)
        self.status_label.configure(foreground=color)
        self.status_var.set(_safe_message(message, 650))

    def _finish(self, outcome: str, message: str, stage: str = "操作") -> None:
        self._set_progress_mode("determinate")
        self.progress["value"] = 0
        self._set_busy(False)
        self._cancel_event = None
        self._extractor = None
        if outcome == "downloaded":
            self.progress["value"] = 100
            self.progress_var.set("下载完成")
            self._set_status("已保存", message, GREEN)
        elif outcome == "resolved":
            self.progress["value"] = 0
            self.progress_var.set("解析完成")
            self._set_status("解析完成", message, TEAL)
        elif outcome == "cancelled":
            self.progress_var.set("已取消")
            self._set_status("已取消", message, MUTED)
        else:
            self._info = None
            self._cache_key = None
            self._cache_time = 0.0
            self.progress_var.set("操作未完成")
            self._set_status(stage + "失败", message, ERROR)

    def cancel(self) -> None:
        if self._busy and self._cancel_event is not None:
            self._cancel_event.set()
            # Interrupt an active response; a request still connecting is
            # cancelled after it returns or reaches its network timeout.
            extractor = self._extractor
            if extractor is not None:
                extractor.cancel()
            self.cancel_button.configure(state="disabled")
            self._set_status("正在取消", "正在取消任务，请稍候…", MUTED)

    def open_folder(self) -> None:
        value = self.folder_var.get().strip()
        if not value:
            self._set_status("请选择目录", "请先填写或选择保存目录。", ERROR)
            return
        try:
            folder = Path(value).expanduser()
            folder.mkdir(parents=True, exist_ok=True)
            os.startfile(str(folder))
        except (OSError, ValueError, AttributeError) as error:
            self._set_status("无法打开目录", _friendly_error(error), ERROR)

    def open_video(self) -> None:
        if self._busy or self._last_download is None:
            return
        try:
            if not self._last_download.is_file():
                self.open_video_button.configure(state="disabled")
                self._last_download = None
                self._set_status("文件不存在", "视频文件可能已被移动或删除，请打开保存目录检查。", ERROR)
                return
            os.startfile(str(self._last_download))
        except (OSError, ValueError, AttributeError) as error:
            self._set_status("无法打开视频", _friendly_error(error), ERROR)

    def close(self) -> None:
        if self._closing:
            return
        self._closing = True
        if self._cancel_event is not None:
            self._cancel_event.set()
        extractor = self._extractor
        if extractor is not None:
            extractor.cancel()
        self.gallery.close()
        for after_id in (self._poll_after, self._settings_after, self._library_after):
            if after_id is not None:
                try:
                    self.root.after_cancel(after_id)
                except tk.TclError:
                    pass
        self._save_settings()
        self.progress.stop()
        self.root.withdraw()
        self._wait_for_worker()

    def _wait_for_worker(self) -> None:
        """Keep Tk alive until the worker's finally blocks have cleaned up."""
        self._poll_after = None
        worker = self._worker
        if (worker is not None and worker.is_alive()) or self.gallery.worker_alive:
            self._poll_after = self.root.after(40, self._wait_for_worker)
            return
        self.root.destroy()
        if self._temporary_library is not None:
            self._temporary_library.cleanup()


def _style_windows_titlebar(window_id: int) -> None:
    """Match the native frame to the library while retaining OS window controls."""
    if os.name != "nt":
        return
    try:
        import ctypes
        from ctypes import wintypes

        user32 = ctypes.WinDLL("user32")
        dwmapi = ctypes.WinDLL("dwmapi")
        user32.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
        user32.GetAncestor.restype = wintypes.HWND
        user32.GetForegroundWindow.restype = wintypes.HWND
        user32.SendMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        user32.SendMessageW.restype = ctypes.c_ssize_t
        user32.RedrawWindow.argtypes = [wintypes.HWND, ctypes.c_void_p, wintypes.HANDLE, wintypes.UINT]
        user32.RedrawWindow.restype = wintypes.BOOL
        dwmapi.DwmSetWindowAttribute.argtypes = [wintypes.HWND, wintypes.DWORD,
                                                ctypes.c_void_p, wintypes.DWORD]
        dwmapi.DwmSetWindowAttribute.restype = ctypes.c_long
        # Tk exposes its client HWND; native caption attributes belong to the
        # outermost frame, whose handle can change when the window is remapped.
        hwnd = user32.GetAncestor(window_id, 2)  # GA_ROOT
        if not hwnd:
            return
        dark = wintypes.BOOL(True)
        for attribute in (20, 19):  # current and older Windows 10 dark-mode IDs
            if dwmapi.DwmSetWindowAttribute(hwnd, attribute, ctypes.byref(dark), ctypes.sizeof(dark)) == 0:
                break
        else:
            return
        if sys.getwindowsversion().build >= 22000:
            for attribute, color in ((35, 0x00161211), (36, 0x00F5F4F4), (34, 0x00161211)):
                value = wintypes.DWORD(color)
                dwmapi.DwmSetWindowAttribute(hwnd, attribute, ctypes.byref(value), ctypes.sizeof(value))
        # Windows 10 may accept the attribute yet leave a white caption until
        # a non-client activation repaint. Preserve the current activation.
        active = user32.GetForegroundWindow() == hwnd
        user32.SendMessageW(hwnd, 0x0086, int(not active), 0)  # WM_NCACTIVATE
        user32.SendMessageW(hwnd, 0x0086, int(active), 0)
        user32.RedrawWindow(hwnd, None, None, 0x0501)  # FRAME | UPDATENOW | INVALIDATE
    except (ImportError, AttributeError, OSError):
        pass


def _enable_windows_dpi_awareness() -> None:
    if os.name != "nt":
        return
    try:
        import ctypes
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except (AttributeError, OSError):
            ctypes.windll.user32.SetProcessDPIAware()
    except (ImportError, AttributeError, OSError):
        pass


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="抖音视频提取桌面工具")
    parser.add_argument("--smoke-test", metavar="图片路径", help="构建界面、尝试截图后自动退出，不启动网络任务")
    parser.add_argument("--library-folder", metavar="目录", help="指定本次浏览的视频目录")
    parser.add_argument("--smoke-page", choices=("library", "download"), default="library")
    arguments = parser.parse_args(argv)
    _enable_windows_dpi_awareness()
    root = tk.Tk()
    app = DouyinClipApp(root, persist_settings=not bool(arguments.smoke_test))
    if arguments.library_folder:
        app.folder_var.set(str(Path(arguments.library_folder).expanduser()))
    app.show_page(arguments.smoke_page)
    root.update_idletasks()
    x = max(0, (root.winfo_screenwidth() - root.winfo_width()) // 2)
    y = max(0, (root.winfo_screenheight() - root.winfo_height()) // 2 - 24)
    root.geometry(f"1180x820+{x}+{y}")
    result = 0
    if arguments.smoke_test:
        started = time.monotonic()
        def capture_and_close() -> None:
            nonlocal result
            if time.monotonic() - started < 0.8 or (not app.gallery.idle and time.monotonic() - started < 20):
                root.after(100, capture_and_close)
                return
            try:
                root.update_idletasks()
                root.lift()
                root.update()
                # Exercise the bundled optional backend when available.
                try:
                    from yt_dlp import YoutubeDL
                    from yt_dlp.extractor.tiktok import DouyinIE
                except ImportError as error:
                    if getattr(sys, "frozen", False):
                        raise RuntimeError("Bundled yt-dlp backend is unavailable") from error
                    print("yt_dlp unavailable; optional backend check skipped.")
                else:
                    assert DouyinIE.suitable("https://www.douyin.com/video/7714822280282475810")
                    with YoutubeDL({"quiet": True, "cachedir": False}):
                        pass
                try:
                    from PIL import ImageGrab
                except ImportError:
                    print("SMOKE_OK: GUI layout updated; Pillow unavailable, screenshot skipped.")
                else:
                    left, top = root.winfo_rootx(), root.winfo_rooty()
                    ImageGrab.grab(
                        bbox=(left, top, left + root.winfo_width(), top + root.winfo_height()),
                        all_screens=True,
                    ).save(arguments.smoke_test)
                    print(f"SMOKE_OK: GUI {root.winfo_width()}x{root.winfo_height()}, screenshot saved.")
            except Exception as error:
                result = 1
                print("SMOKE_FAILED: " + _safe_message(error))
            finally:
                app.close()
        root.after(350, capture_and_close)
    root.mainloop()
    return result


if __name__ == "__main__":
    raise SystemExit(main())
