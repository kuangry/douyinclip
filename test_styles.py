"""Theme integration checks: preferences and state survive real UI restyling."""
import json
from pathlib import Path
import re
import tempfile
import threading
import time
import tkinter as tk
import unittest
from unittest.mock import patch

import app
from douyin_core import VideoInfo
from themes import CATALOG, DEFAULT_THEME
import ui_theme as ui


class StyleSwitchTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.folder = Path(self.temp.name)
        self.root = tk.Tk()
        self.root.withdraw()
        self.errors = []
        self.root.report_callback_exception = lambda *value: self.errors.append(value[1])
        self.thumb = patch.object(app.VideoLibrary, "thumbnail", return_value=None)
        self.thumb.start()
        self.addCleanup(self.thumb.stop)
        self.path_patch = patch.object(app, "_settings_path", return_value=self.folder / "settings.json")
        self.path_patch.start()
        self.addCleanup(self.path_patch.stop)
        with patch.object(app, "_read_settings", return_value={}):
            self.gui = app.DouyinClipApp(self.root, persist_settings=False, library_dir=self.folder / "index")
        self.gui.folder_var.set(str(self.folder))
        self.root.update()
        self.addCleanup(self.cleanup)

    def cleanup(self):
        if self.root.winfo_exists():
            picker = self.gui._theme_picker
            if picker is not None and picker.winfo_exists():
                picker.close()
            self.gui.progress.stop()
            self.gui.gallery.close()
            if self.gui.gallery._worker is not None:
                self.gui.gallery._worker.join(3)
            for token in self.root.tk.call("after", "info"):
                self.root.after_cancel(token)
            self.root.destroy()
        ui.set_theme()
        self.assertEqual(self.errors, [])

    def wait(self, condition, timeout=4):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if condition():
                return
            self.root.tk.dooneevent(tk._tkinter.ALL_EVENTS | tk._tkinter.DONT_WAIT)
            time.sleep(.002)
        self.fail("Theme UI work did not complete")

    def info(self):
        return VideoInfo("7715137957770968511", "主题切换 #完整标签", "离线作者", 12.5, 1080, 1920,
                         ["https://example.com/offline.mp4"], "offline")

    def make_video(self):
        path = self.folder / "clip.mp4"
        path.write_bytes(b"offline video fixture")
        entry = self.gui.library.record_download(path, title="主题切换 #完整标签", author="离线作者")
        self.gui.gallery.refresh()
        self.wait(lambda: self.gui.gallery.idle and bool(self.gui.gallery.entries))
        return entry

    def test_all_ten_styles_apply_without_replacing_model_or_accumulating_bindings(self):
        model = self.gui.gallery
        worker_queue = model._tasks
        trace_count = len(self.gui.status_var.trace_info())
        wheel_bindings = self.root.bind_all("<MouseWheel>")
        for theme in CATALOG:
            self.gui.apply_theme(theme.id)
            self.root.update()
            self.assertEqual(self.gui.theme_id, theme.id)
            self.assertEqual(self.root.cget("bg"), theme.bg)
            self.assertEqual(self.gui.gallery.cget("bg"), theme.bg)
            self.assertIs(self.gui.gallery, model)
            self.assertIs(model._tasks, worker_queue)
            self.assertEqual(len(self.gui.status_var.trace_info()), trace_count)
            self.assertEqual(self.root.bind_all("<MouseWheel>"), wheel_bindings)

    def test_switch_retains_input_metadata_filters_and_advanced_panel(self):
        self.make_video()
        self.gui.share_text.insert("1.0", "7715137957770968511")
        self.root.update()
        info = self.info()
        self.gui._info = info
        self.gui._cache_key = ("7715137957770968511", "")
        self.gui._cache_time = time.monotonic()
        self.gui._show_info(info)
        self.gui.gallery.search_var.set("完整标签")
        self.gui.gallery._set_sort("文件大小")
        self.gui.toggle_advanced()
        self.gui.show_page("download")
        self.gui.apply_theme("ink")
        self.root.update()
        self.assertEqual(self.gui.share_text.get("1.0", "end-1c"), "7715137957770968511")
        self.assertIs(self.gui._info, info)
        self.assertEqual(self.gui._cache_key, ("7715137957770968511", ""))
        self.assertEqual(self.gui.gallery.search_var.get(), "完整标签")
        self.assertEqual(self.gui.gallery.sort_var.get(), "文件大小")
        self.assertEqual(self.gui.gallery.sort_menu.cget("text"), "文件大小")
        self.assertEqual(len(self.gui.gallery.filtered), 1)
        self.assertTrue(self.gui._advanced_open)
        self.assertEqual(self.gui._page, "download")

    def test_queued_favorite_is_durable_across_switch(self):
        self.make_video()
        gallery = self.gui.gallery
        gallery.toggle_favorite(gallery.entries[0])
        worker = gallery._worker
        self.gui.apply_theme("notes")
        self.assertIs(gallery._worker, worker)
        self.wait(lambda: gallery.idle and gallery.entries[0].favorite)
        self.assertTrue(self.gui.library.scan(self.folder)[0].favorite)

    def test_running_download_survives_switch_and_returns_to_library(self):
        entered = threading.Event()
        release = threading.Event()
        self.addCleanup(release.set)
        info = self.info()
        class OfflineExtractor:
            def __init__(self, cookie_file=None, cancel_event=None, emit=None):
                self.cancel_event = cancel_event
            def resolve(self, share):
                return info
            def download(self, info, folder):
                entered.set()
                release.wait()
                path = Path(folder) / "download.mp4"
                path.write_bytes(b"offline fixture")
                return path
            def cancel(self):
                self.cancel_event.set()
                release.set()
        self.gui.share_text.insert("1.0", "7715137957770968511")
        self.root.update()
        with patch.object(app, "Extractor", OfflineExtractor):
            self.gui.start_download()
            self.wait(entered.is_set)
            worker = self.gui._worker
            self.gui._set_progress_mode("determinate")
            self.gui.progress["value"] = 42
            self.gui.apply_theme("glass")
            self.assertIs(self.gui._worker, worker)
            self.assertTrue(self.gui._busy)
            self.assertEqual(float(self.gui.progress["value"]), 42)
            self.assertEqual(self.gui.share_text.cget("state"), "disabled")
            release.set()
            self.wait(lambda: not self.gui._busy and self.gui.gallery.idle and bool(self.gui.gallery.entries))
        self.assertEqual(self.gui.theme_id, "glass")
        self.assertEqual(self.gui._page, "library")
        self.assertEqual(self.gui.gallery.entries[0].title, info.title)

    def test_theme_preference_is_persisted_and_used_by_a_new_app(self):
        self.gui._persist_settings = True
        self.gui.cookie_var.set(str(self.folder / "cookie-path-only.txt"))
        self.gui.apply_theme("botanical")
        saved = app._read_settings()
        self.assertEqual(saved["theme"], "botanical")
        self.assertEqual(saved["download_dir"], str(self.folder))
        self.assertEqual(saved["cookie_file"], str(self.folder / "cookie-path-only.txt"))
        other = tk.Tk()
        other.withdraw()
        try:
            fresh = app.DouyinClipApp(other, persist_settings=False, library_dir=self.folder / "index2")
            self.assertEqual(fresh.theme_id, "botanical")
            self.assertEqual(other.cget("bg"), ui.get_theme().bg)
            fresh.gallery.close()
            fresh.progress.stop()
            for token in other.tk.call("after", "info"):
                other.after_cancel(token)
        finally:
            other.destroy()

    def test_unknown_theme_uses_default_without_losing_paths(self):
        self.assertTrue(app._write_settings(str(self.folder), "chosen-path.txt", "unknown-theme"))
        saved = app._read_settings()
        self.assertEqual(saved["theme"], DEFAULT_THEME)
        self.assertEqual(saved["download_dir"], str(self.folder))
        self.assertEqual(saved["cookie_file"], "chosen-path.txt")

    def test_chooser_preview_cancel_and_apply_have_separate_effects(self):
        self.root.deiconify()
        self.root.update()
        picker = self.gui.open_theme_picker()
        self.root.update()
        self.assertEqual(len(picker._tiles), 10)
        picker.select("pixel")
        self.assertEqual(self.gui.theme_id, DEFAULT_THEME)
        picker.close()
        self.root.update()
        self.assertIsNone(self.root.grab_current())
        picker = self.gui.open_theme_picker()
        self.root.update()
        picker.select("swiss")
        picker.apply()
        self.root.update()
        self.assertEqual(self.gui.theme_id, "swiss")
        self.assertIsNone(self.root.grab_current())


class ThemeCatalogTests(unittest.TestCase):
    def test_ten_expected_styles_have_valid_colors_and_readable_text(self):
        self.assertEqual([theme.id for theme in CATALOG], ["ink", "glass", "notes", "swiss", "brutal",
                          "aurora", "botanical", "pixel", "architecture", "chrome"])
        def luminance(color):
            values = [int(color[index:index + 2], 16) / 255 for index in (1, 3, 5)]
            linear = [value / 12.92 if value <= .04045 else ((value + .055) / 1.055) ** 2.4 for value in values]
            return sum(value * weight for value, weight in zip(linear, (.2126, .7152, .0722)))
        def contrast(a, b):
            first, second = sorted((luminance(a), luminance(b)))
            return (second + .05) / (first + .05)
        for theme in CATALOG:
            for key in ("bg", "sidebar", "surface", "field", "hover", "text", "secondary", "muted",
                        "accent", "accent_hover", "accent_text", "line", "select", "error", "success"):
                self.assertRegex(getattr(theme, key), r"^#[0-9A-Fa-f]{6}$", f"{theme.id}.{key}")
            self.assertGreaterEqual(contrast(theme.text, theme.bg), 4.5, theme.id)
            self.assertGreaterEqual(contrast(theme.text, theme.surface), 4.5, theme.id)
            self.assertGreaterEqual(contrast(theme.accent_text, theme.accent), 4.5, theme.id)


if __name__ == "__main__":
    unittest.main(verbosity=2)
