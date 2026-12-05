"""Real Tk gallery behavior with temporary videos and a known image fixture."""
from dataclasses import replace
from pathlib import Path
import tempfile
import threading
import time
import tkinter as tk
import unittest
from unittest.mock import patch

from PIL import Image

from gallery import GalleryView, PAGE_SIZE
from video_library import VideoEntry, VideoLibrary


class GalleryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.videos = self.base / "videos"
        self.videos.mkdir()
        self.library = VideoLibrary(self.base / "catalogue")
        self.cover = self.base / "test-cover.png"
        Image.new("RGB", (240, 400), "#7198A8").save(self.cover)
        self.thumb = patch.object(self.library, "thumbnail", return_value=self.cover)
        self.thumb.start()
        self.addCleanup(self.thumb.stop)
        self.root = tk.Tk()
        self.root.withdraw()
        self.addCleanup(self.destroy)
        self.errors = []
        self.root.report_callback_exception = lambda *error: self.errors.append(error)
        self.folder = tk.StringVar(self.root, str(self.videos))
        self.downloads = []
        self.plays = []
        self.view = GalleryView(self.root, library=self.library, folder_var=self.folder,
                                on_download=lambda: self.downloads.append(True),
                                on_choose_folder=lambda: None, on_open_folder=lambda: None,
                                on_play=lambda path, title: self.plays.append((path, title)))
        self.view.pack(fill="both", expand=True)
        self.root.update()

    def destroy(self):
        self.view.close()
        if self.view._worker:
            self.view._worker.join(timeout=3)
        try:
            for token in self.root.tk.call("after", "info"):
                try:
                    self.root.after_cancel(token)
                except tk.TclError:
                    pass
            self.root.destroy()
        except tk.TclError:
            pass

    def wait(self, condition=None):
        condition = condition or (lambda: self.view.idle)
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline:
            self.root.update()
            if condition():
                self.root.update()
                break
            time.sleep(0.005)
        self.assertTrue(condition(), "gallery work never completed")
        self.assertEqual(self.errors, [])

    def make_video(self, name, **metadata):
        path = self.videos / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"video fixture")
        return self.library.record_download(path, **metadata)

    def test_root_collection_is_distinct_from_child_named_unclassified(self):
        root_path = self.videos / "root.mp4"
        child_path = self.videos / "未分类" / "child.mp4"
        self.make_video("root.mp4", title="根视频")
        self.make_video("未分类/child.mp4", title="子目录视频")
        self.view.refresh()
        self.wait()
        collections = {entry.path: entry.collection for entry in self.view.entries}
        self.assertEqual(collections[root_path], "")
        self.assertEqual(collections[child_path], "未分类")
        self.view._select_collection("")
        self.assertEqual([entry.path for entry in self.view.filtered], [root_path])
        self.view._select_collection("未分类")
        self.assertEqual([entry.path for entry in self.view.filtered], [child_path])
        self.view._select_collection(None)
        self.assertEqual(len(self.view.filtered), 2)

    def test_favorites_navigation_clears_old_search_and_folder_filter(self):
        matching = self.make_video("旅行/a.mp4", title="旅行", author="小鱼")
        other = self.make_video("美食/b.mp4", title="晚餐", author="大鱼")
        self.library.set_favorite(matching.path, True)
        self.library.set_favorite(other.path, True)
        self.view.refresh()
        self.wait()
        self.view._select_collection("旅行")
        self.view.search_var.set("no match")
        self.view._apply_filter()
        self.assertEqual(self.view.filtered, [])
        self.view.set_favorites(True)
        self.assertEqual({entry.path for entry in self.view.filtered}, {matching.path, other.path})
        self.assertEqual(self.view.search_var.get(), "")
        self.assertIsNone(self.view._collection)

    def test_slow_thumbnail_does_not_block_favorite_persistence_or_close(self):
        entry = self.make_video("slow.mp4", title="封面解码缓慢")
        started = threading.Event()
        release = threading.Event()
        def slow_thumbnail(_entry):
            started.set()
            release.wait(3)
            return self.cover
        with patch.object(self.library, "thumbnail", side_effect=slow_thumbnail):
            self.view.refresh()
            deadline = time.monotonic() + 2
            while not started.is_set() and time.monotonic() < deadline:
                self.root.update()
                time.sleep(0.005)
            self.assertTrue(started.is_set())
            self.view.toggle_favorite(next(item for item in self.view.entries if item.path == entry.path))
            deadline = time.monotonic() + 2
            while time.monotonic() < deadline:
                self.root.update()
                saved = VideoLibrary(self.library.data_dir).scan(self.videos)
                if saved and saved[0].favorite:
                    break
                time.sleep(0.01)
            self.assertTrue(saved[0].favorite, "a blocked cover decoder must not block durable writes")
            self.view.close()
            self.view._worker.join(timeout=0.5)
            self.assertFalse(self.view.worker_alive)
            release.set()
        self.assertTrue(entry.path.is_file())

    def test_scans_real_files_and_draws_thumbnail_without_worker_tk_calls(self):
        entry = self.make_video("中文视频.mp4", title="春日旅行", author="作者", duration=19.967)
        thread_ids = []
        main_thread = threading.get_ident()
        original_after = self.view.after
        def checked_after(*args):
            thread_ids.append(threading.get_ident())
            self.assertEqual(threading.get_ident(), main_thread)
            return original_after(*args)
        with patch.object(self.view, "after", checked_after):
            self.view.refresh()
            self.wait()
        self.assertEqual([item.title for item in self.view.entries], ["春日旅行"])
        self.assertIn(str(entry.path), self.view._photos)
        self.assertEqual(self.view._requested, set())
        self.assertTrue(thread_ids)

    def test_search_folder_and_favorite_filters_are_composable(self):
        first = self.make_video("旅行/a.mp4", title="海边旅行", author="小鱼")
        self.make_video("美食/b.mp4", title="晚餐", author="大鱼")
        self.library.set_favorite(first.path, True)
        self.view.refresh()
        self.wait()
        self.view.search_var.set("小鱼")
        self.view._select_collection("旅行")
        self.view.set_favorites(True)
        self.assertEqual([item.path for item in self.view.filtered], [first.path])
        self.view.search_var.set("不存在")
        self.view._apply_filter()
        self.assertEqual(self.view.filtered, [])
        self.view.clear_filters()
        self.assertEqual(len(self.view.filtered), 2)
        self.assertEqual(self.view.heading.cget("text"), "我的视频")

    def test_toggle_favorite_persists_across_refresh_and_library_reopen(self):
        entry = self.make_video("a.mp4", title="收藏验证")
        self.view.refresh()
        self.wait()
        self.view.toggle_favorite(self.view.entries[0])
        self.wait()
        self.assertTrue(self.view.entries[0].favorite)
        reopened = VideoLibrary(self.library.data_dir)
        self.assertTrue(reopened.scan(self.videos)[0].favorite)
        self.view.set_favorites(True)
        self.view.toggle_favorite(self.view.entries[0])
        self.wait()
        self.assertEqual(self.view.filtered, [])
        self.assertTrue(entry.path.is_file())

    def test_new_download_is_recorded_without_signed_urls_or_duplicate_entries(self):
        path = self.videos / "download.mp4"
        path.write_bytes(b"video")
        self.view.add_download(path, title="新视频", author="作者", duration=9.0, video_id="123")
        self.wait()
        self.assertEqual(len(self.view.entries), 1)
        self.assertEqual(self.view.entries[0].title, "新视频")
        self.view.add_download(path, title="新视频", author="作者", duration=9.0, video_id="123")
        self.wait()
        self.assertEqual(len(self.view.entries), 1)
        self.assertIn("已加入视频库", self.view.notice_var.get())

    def test_missing_thumbnail_keeps_card_playable_and_opens_actual_file(self):
        entry = self.make_video("a.mp4")
        self.thumb.stop()
        with patch.object(self.library, "thumbnail", side_effect=OSError("decoder unavailable")):
            self.view.refresh()
            self.wait()
        self.assertIn(str(entry.path), self.view._cards)
        self.assertEqual(self.view._requested, set())
        with patch("os.startfile") as opener:
            played = []
            self.view.on_play = lambda path, title: played.append((path, title))
            self.view._cards[str(entry.path)][0].event_generate("<Button-1>")
            self.root.update()
            self.view.play(entry)
        self.assertIn((entry.path, entry.title), played)
        opener.assert_not_called()

    def test_deleted_video_disappears_on_refresh(self):
        entry = self.make_video("gone.mp4")
        self.view.refresh()
        self.wait()
        entry.path.unlink()
        self.view.refresh()
        self.wait()
        self.assertEqual(self.view.entries, [])
        self.assertEqual(self.view._cards, {})
        self.assertIn("还没有视频", self.view.empty_title.cget("text"))

    def test_pagination_limits_cards_until_requested(self):
        for number in range(PAGE_SIZE + 3):
            self.make_video(f"{number:02}.mp4", title=f"视频 {number}")
        self.view.refresh()
        self.wait()
        self.assertEqual(len(self.view.entries), PAGE_SIZE + 3)
        self.assertEqual(len(self.view._cards), PAGE_SIZE)
        self.view._load_more()
        self.wait()
        self.assertEqual(len(self.view._cards), PAGE_SIZE + 3)

    def test_blank_folder_does_not_scan_working_directory(self):
        self.folder.set("")
        with patch.object(self.library, "scan") as scan:
            self.view.refresh()
            self.root.update()
        scan.assert_not_called()
        self.assertEqual(self.view.entries, [])
        self.assertIn("请选择", self.view.notice_var.get())

    def test_stale_scan_failure_cannot_clear_current_results(self):
        entry = self.make_video("current.mp4")
        self.view.entries = [entry]
        self.view._generation = 2
        self.view._results.put((1, "error", "scan"))
        self.view._drain()
        self.assertEqual(self.view.entries, [entry])

    def test_close_finishes_already_queued_favorite_write(self):
        entry = self.make_video("a.mp4")
        self.view.toggle_favorite(entry)
        self.view.close()
        self.view._worker.join(timeout=2)
        self.assertFalse(self.view.worker_alive)
        self.assertTrue(VideoLibrary(self.library.data_dir).scan(self.videos)[0].favorite)
        self.assertEqual(self.view._poll_after, None)


if __name__ == "__main__":
    unittest.main(verbosity=2)
