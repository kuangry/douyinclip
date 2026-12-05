"""GUI task lifecycle regressions using real Tk and offline extractor fixtures."""
import queue
import tempfile
import threading
import time
import tkinter as tk
import unittest
from pathlib import Path
from unittest.mock import patch

import app
from douyin_core import Cancelled, ExtractionError, VideoInfo

VID = "7714822280282475810"


def video():
    return VideoInfo(VID, "离线测试视频", "测试作者", 12.345, 1920, 1080,
                     ["https://example.com/video.mp4"], "offline fixture")


class AppTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = tk.Tk()
        self.root.withdraw()
        self.addCleanup(self.destroy_root)
        self.errors = []
        self.root.report_callback_exception = lambda *error: self.errors.append(error)
        with patch.object(app, "_read_settings", return_value={}):
            self.gui = app.DouyinClipApp(self.root, persist_settings=False)
        self.gui.folder_var.set(self.temp.name)
        self.gui.share_text.insert("1.0", VID)
        self.root.update()

    def destroy_root(self):
        try:
            if self.root.winfo_exists():
                if hasattr(self, "gui"):
                    self.gui.progress.stop()
                    for token in (self.gui._poll_after, self.gui._settings_after):
                        if token is not None:
                            self.root.after_cancel(token)
                self.root.destroy()
        except tk.TclError:
            pass

    def run_until(self, condition, timeout=2.0):
        deadline = time.monotonic() + timeout
        while not condition() and time.monotonic() < deadline:
            self.root.update()
            time.sleep(0.005)
        self.root.update()
        self.assertTrue(condition(), "GUI did not complete the task before the deadline")
        self.assertEqual(self.errors, [])

    def extractor_class(self, *, failure=False, download=False):
        class OfflineExtractor:
            def __init__(self, cookie_file=None, cancel_event=None, emit=None):
                self.cancel_event = cancel_event

            def resolve(self, share):
                # Complete after the first UI polling interval; no status/progress
                # notification should be needed to deliver a terminal message.
                if self.cancel_event.wait(0.10):
                    raise Cancelled()
                if failure:
                    raise ExtractionError("离线模拟解析失败")
                return video()

            def download(self, info, folder):
                path = Path(folder) / "offline.mp4"
                path.write_bytes(b"offline fixture")
                return path

            def cancel(self):
                self.cancel_event.set()
        return OfflineExtractor

    def test_resolve_delivers_terminal_message_without_status_emit(self):
        with patch.object(app, "Extractor", self.extractor_class()):
            self.gui.start_resolve()
            self.run_until(lambda: not self.gui._busy)
        self.assertEqual(self.gui.state_label.cget("text"), "解析完成")
        self.assertEqual(self.gui.title_var.get(), "离线测试视频")
        self.assertIsNone(self.gui._poll_after)

    def test_error_delivers_terminal_message_without_status_emit(self):
        with patch.object(app, "Extractor", self.extractor_class(failure=True)):
            self.gui.start_resolve()
            self.run_until(lambda: not self.gui._busy)
        self.assertEqual(self.gui.state_label.cget("text"), "解析失败")
        self.assertIn("离线模拟解析失败", self.gui.status_var.get())
        self.assertEqual(float(self.gui.progress["value"]), 0)

    def test_download_enables_open_file_and_finishes_progress(self):
        with patch.object(app, "Extractor", self.extractor_class()):
            self.gui.start_download()
            self.run_until(lambda: not self.gui._busy)
        self.assertEqual(self.gui.state_label.cget("text"), "已保存")
        self.assertEqual(float(self.gui.progress["value"]), 100)
        self.assertEqual(str(self.gui.open_video_button.cget("state")), "normal")
        self.assertTrue(self.gui._last_download.is_file())

    def test_worker_only_queues_messages_without_calling_tk(self):
        checked_threads = []
        original_after = self.root.after
        owner = threading.get_ident()

        def checked_after(*args):
            checked_threads.append(threading.get_ident())
            if threading.get_ident() != owner:
                raise AssertionError("worker thread called Tk.after")
            return original_after(*args)

        class EmittingExtractor(self.extractor_class()):
            def __init__(self, **kwargs):
                super().__init__(**kwargs)
                self.emit = kwargs["emit"]

            def resolve(self, share):
                self.emit({"type": "status", "message": "解析中"})
                return super().resolve(share)

        with patch.object(app, "Extractor", EmittingExtractor), \
                patch.object(self.root, "after", checked_after):
            self.gui.start_resolve()
            self.run_until(lambda: not self.gui._busy)
        self.assertTrue(checked_threads)
        self.assertEqual(set(checked_threads), {owner})
        self.assertEqual(self.gui.state_label.cget("text"), "解析完成")

    def test_cancel_completes_and_resets_partial_progress(self):
        with patch.object(app, "Extractor", self.extractor_class()):
            self.gui.start_resolve()
            self.gui._set_progress_mode("determinate")
            self.gui.progress["value"] = 45
            self.gui.cancel()
            self.run_until(lambda: not self.gui._busy)
        self.assertEqual(self.gui.state_label.cget("text"), "已取消")
        self.assertEqual(float(self.gui.progress["value"]), 0)
        self.assertEqual(str(self.gui.cancel_button.cget("state")), "disabled")

    def test_stale_job_is_ignored_and_large_queue_drains_fully(self):
        self.gui._job = 2
        self.gui._messages.put({"job": 1, "type": "error", "message": "stale"})
        for index in range(350):
            self.gui._messages.put({"job": 2, "type": "status", "message": str(index)})
        self.gui._schedule_drain()
        self.run_until(lambda: self.gui._messages.empty())
        self.assertEqual(self.gui.status_var.get(), "349")
        self.assertIsNone(self.gui._poll_after)

    def test_close_returns_promptly_and_waits_for_worker_cleanup(self):
        started = threading.Event()
        cancel = threading.Event()
        cleaned = threading.Event()
        release = threading.Event()
        self.addCleanup(release.set)

        def work():
            part = Path(self.temp.name) / ".douyinclip-close.part"
            part.write_bytes(b"partial")
            started.set()
            try:
                cancel.wait(1)
                release.wait(2)
            finally:
                part.unlink(missing_ok=True)
                cleaned.set()

        self.gui._worker = threading.Thread(target=work, daemon=True)
        self.gui._cancel_event = cancel
        self.gui._busy = True
        self.gui._worker.start()
        self.assertTrue(started.wait(1))
        before = time.monotonic()
        self.gui.close()
        elapsed = time.monotonic() - before
        self.assertLess(elapsed, 0.25, "close() must not join the worker on the Tk thread")
        self.assertTrue(self.root.winfo_exists(), "root must outlive cleanup")
        self.assertTrue(cancel.is_set())
        release.set()
        self.gui._worker.join(timeout=2)
        self.assertTrue(cleaned.is_set())
        self.assertEqual(list(Path(self.temp.name).glob("*.part")), [])
        deadline = time.monotonic() + 1
        while time.monotonic() < deadline:
            try:
                self.root.update()
                if not self.root.winfo_exists():
                    break
            except tk.TclError:
                break
            time.sleep(0.01)
        else:
            self.fail("root was not destroyed after the worker finished")

    def test_invalid_cookie_path_does_not_start_worker(self):
        self.gui.cookie_var.set(str(Path(self.temp.name) / "missing.txt"))
        with patch.object(app, "Extractor") as factory:
            self.gui.start_resolve()
        self.assertFalse(self.gui._busy)
        factory.assert_not_called()
        self.assertEqual(self.gui.state_label.cget("text"), "Cookie 文件无效")


if __name__ == "__main__":
    unittest.main(verbosity=2)
