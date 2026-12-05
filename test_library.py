"""Offline regressions for local indexing, privacy and thumbnail caching."""
import json
import math
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch

import multiprocessing
import stat
import subprocess
import time
from types import SimpleNamespace
from contextlib import contextmanager
from PIL import Image
import thumbnailer
from video_library import VideoLibrary, _MAX_INDEX_BYTES


def _favorite_process(data_dir, paths, barrier):
    library = VideoLibrary(Path(data_dir))
    original_save = library._save

    def slow_save(records):
        # Force overlapping read/modify/write intervals across independent apps.
        time.sleep(0.025)
        original_save(records)

    library._save = slow_save
    barrier.wait(timeout=10)
    for path in paths:
        library.set_favorite(Path(path), True)


class LibraryTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.base = Path(self.temporary.name)
        self.media = self.base / "videos"
        self.media.mkdir()
        self.library = VideoLibrary(self.base / "data")

    def video(self, name="first.mp4"):
        path = self.media / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"offline video fixture")
        return path

    def test_scan_filters_formats_hidden_paths_and_sorts(self):
        first = self.video()
        second = self.video("旅途/second.MOV")
        self.video(".hidden.mp4")
        self.video(".private/third.mp4")
        self.video("ignore.txt")
        os.utime(first, (100, 100))
        os.utime(second, (200, 200))
        entries = self.library.scan(self.media)
        self.assertEqual([entry.path for entry in entries], [second, first])
        self.assertEqual([entry.collection for entry in entries], ["旅途", ""])
        self.assertEqual(entries[0].title, "second")
        self.assertEqual(entries[0].size, second.stat().st_size)
        self.assertEqual(entries[0].key, os.path.normcase(str(second.absolute())))

    def test_metadata_deduplicates_and_favorites_survive_new_instances(self):
        path = self.video()
        original = self.library.record_download(path, title="真实标题", author="作者", duration=12.5,
                                                video_id="123456789")
        self.library.set_favorite(path, True)
        again = self.library.record_download(path.parent / "." / path.name, duration=float("nan"))
        entry, = VideoLibrary(self.library.data_dir).scan(self.media)
        self.assertEqual(entry.title, "真实标题")
        self.assertEqual(entry.author, "作者")
        self.assertEqual(entry.duration, 12.5)
        self.assertTrue(entry.favorite)
        self.assertEqual(entry.added_at, original.added_at)
        self.assertEqual(again.key, entry.key)
        records = json.loads(self.library.index_path.read_text(encoding="utf-8"))["videos"]
        self.assertEqual(len(records), 1)
        self.library.set_favorite(path, False)
        self.assertFalse(self.library.scan(self.media)[0].favorite)

    def test_moved_or_missing_media_never_becomes_a_ghost_entry(self):
        path = self.video()
        self.library.record_download(path, title="原标题")
        moved = path.with_name("moved.mp4")
        path.rename(moved)
        entry, = self.library.scan(self.media)
        self.assertEqual(entry.path, moved)
        self.assertEqual(entry.title, "moved")
        moved.unlink()
        self.assertEqual(self.library.scan(self.media), [])

    def test_cancellation_and_missing_directory(self):
        self.video()
        cancel = threading.Event()
        cancel.set()
        self.assertEqual(self.library.scan(self.media, cancel), [])
        self.assertEqual(self.library.scan(self.base / "missing"), [])

    def test_symbolic_directories_and_files_are_not_followed(self):
        path = self.video()
        try:
            (self.media / "link.mp4").symlink_to(path)
            (self.media / "cycle").symlink_to(self.media, target_is_directory=True)
        except OSError:
            self.skipTest("Host does not allow symlink creation")
        self.assertEqual([entry.path for entry in self.library.scan(self.media)], [path])

    def test_metadata_whitelist_removes_urls_and_invalid_numbers(self):
        path = self.video()
        self.library.record_download(path, title="标题 https://example.com/v?signature=secret",
                                     author="https://example.com/?cookie=secret", duration=math.inf,
                                     video_id="https://example.com/?token=secret")
        payload = self.library.index_path.read_text(encoding="utf-8")
        self.assertNotIn("https://", payload)
        self.assertNotIn("secret", payload)
        entry, = self.library.scan(self.media)
        self.assertEqual(entry.duration, 0)
        self.assertEqual(entry.title, "标题")
        records = json.loads(payload)["videos"]
        record = records[entry.key]
        record["cookies"] = "private-cookie"
        record["signed_url"] = "private-token"
        self.library.index_path.write_text(json.dumps({"videos": records}), encoding="utf-8")
        self.library.set_favorite(path, True)
        payload = self.library.index_path.read_text(encoding="utf-8")
        self.assertNotIn("private-cookie", payload)
        self.assertNotIn("private-token", payload)

    def test_corrupt_or_oversized_index_scan_still_shows_media(self):
        self.video()
        self.library.data_dir.mkdir()
        for content in (b"{broken", b" " * (_MAX_INDEX_BYTES + 1)):
            self.library.index_path.write_bytes(content)
            self.assertEqual(len(self.library.scan(self.media)), 1)
            with self.assertRaises(OSError):
                self.library.set_favorite(self.media / "first.mp4", True)

    def test_index_io_failure_keeps_completed_video(self):
        path = self.video()
        inaccessible = self.base / "not-a-folder"
        inaccessible.write_bytes(b"existing file")
        library = VideoLibrary(inaccessible)
        with self.assertRaises(OSError):
            library.record_download(path)
        self.assertTrue(path.is_file())
        self.assertEqual(len(library.scan(self.media)), 1)

    def test_concurrent_instances_do_not_lose_favorites(self):
        paths = [self.video(f"{index}.mp4") for index in range(12)]
        threads = [threading.Thread(target=VideoLibrary(self.library.data_dir).set_favorite,
                                    args=(path, True)) for path in paths]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(3)
            self.assertFalse(thread.is_alive())
        self.assertEqual(sum(entry.favorite for entry in self.library.scan(self.media)), 12)

    def test_atomic_save_failure_preserves_previous_index(self):
        path = self.video()
        self.library.record_download(path, title="原记录")
        previous = self.library.index_path.read_bytes()
        with patch("video_library.os.replace", side_effect=PermissionError("index locked")):
            with self.assertRaises(OSError):
                self.library.set_favorite(path, True)
        self.assertEqual(self.library.index_path.read_bytes(), previous)
        self.assertEqual(list(self.library.data_dir.glob(".library-*.tmp")), [])
        self.assertTrue(path.exists())

    def test_explicit_junction_root_matches_download_and_favorite_paths(self):
        if os.name != "nt":
            self.skipTest("Windows junction integration")
        path = self.video()
        selected = self.base / "selected-junction"
        cycle = self.media / "internal-cycle"
        for link in (selected, cycle):
            result = subprocess.run(["cmd", "/c", "mklink", "/J", str(link), str(self.media)],
                                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                    timeout=5, check=False)
            if result.returncode:
                self.skipTest("Host cannot create junctions")
        self.library.record_download(path, title="下载标题")
        alias = selected / path.name
        self.library.set_favorite(alias, True)
        entry, = self.library.scan(selected)
        self.assertEqual(entry.path, path.resolve())
        self.assertEqual(entry.title, "下载标题")
        self.assertTrue(entry.favorite)
        self.assertEqual(thumbnailer.cache_key(alias), thumbnailer.cache_key(path))
        self.library.record_download(alias, author="同一作者")
        records = json.loads(self.library.index_path.read_text(encoding="utf-8"))["videos"]
        self.assertEqual(len(records), 1)

    def test_cloud_reparse_files_are_listed_but_name_surrogate_links_are_skipped(self):
        cloud = self.video("cloud.mp4")
        link = self.video("redirect.mp4")
        raw_stat = cloud.stat()

        def child(path, tag):
            info = SimpleNamespace(st_mode=stat.S_IFREG, st_file_attributes=0x400,
                                   st_reparse_tag=tag, st_size=raw_stat.st_size,
                                   st_mtime=raw_stat.st_mtime)
            return SimpleNamespace(path=str(path), stat=lambda **kwargs: info)

        @contextmanager
        def scandir(path):
            self.assertEqual(path, self.media.resolve())
            yield [child(cloud, 0x9000301A), child(link, 0xA000000C)]

        with patch("video_library.os.scandir", side_effect=scandir):
            entries = self.library.scan(self.media)
        self.assertEqual([entry.path for entry in entries], [cloud])

    def test_unknown_internal_reparse_directory_is_not_enumerated(self):
        folder = self.media / "unknown-handler"
        folder.mkdir()
        info = SimpleNamespace(st_mode=stat.S_IFDIR, st_file_attributes=0x400, st_reparse_tag=0)
        child = SimpleNamespace(path=str(folder), stat=lambda **kwargs: info)

        @contextmanager
        def scandir(path):
            self.assertEqual(path, self.media.resolve())
            yield [child]

        with patch("video_library.os.scandir", side_effect=scandir):
            self.assertEqual(self.library.scan(self.media), [])

    def test_root_collection_does_not_collide_with_named_subfolder(self):
        root = self.video("root.mp4")
        nested = self.video("未分类/nested.mp4")
        entries = {entry.path: entry.collection for entry in self.library.scan(self.media)}
        self.assertEqual(entries[root], "")
        self.assertEqual(entries[nested], "未分类")

    def test_independent_process_writers_preserve_all_favorites(self):
        paths = [self.video(f"process-{index}.mp4") for index in range(9)]
        context = multiprocessing.get_context("spawn")
        barrier = context.Barrier(3)
        workers = [context.Process(target=_favorite_process,
                                   args=(str(self.library.data_dir),
                                         [str(path) for path in paths[index::3]], barrier))
                   for index in range(3)]
        for worker in workers:
            worker.start()
        try:
            for worker in workers:
                worker.join(15)
                self.assertFalse(worker.is_alive(), "Metadata writer did not finish")
                self.assertEqual(worker.exitcode, 0)
        finally:
            for worker in workers:
                if worker.is_alive():
                    worker.terminate()
                    worker.join(3)
        self.assertEqual(sum(entry.favorite for entry in self.library.scan(self.media)), 9)

    def test_thumbnail_failure_does_not_break_scan(self):
        entry = self.library.record_download(self.video())
        with patch("video_library.ensure_thumbnail", side_effect=OSError("No decoder")):
            self.assertIsNone(self.library.thumbnail(entry))
        self.assertEqual(len(self.library.scan(self.media)), 1)


class ThumbnailTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.base = Path(self.temporary.name)
        self.video = self.base / "video.mp4"
        self.video.write_bytes(b"fixture")
        self.cache = self.base / "cache"

    def frame(self):
        return Image.new("RGB", (320, 180), (70, 120, 180))

    def test_cache_hit_and_size_or_timestamp_changes_invalidate(self):
        with patch("thumbnailer._extract_thumbnail", side_effect=lambda path: self.frame()) as extract:
            first = thumbnailer.ensure_thumbnail(self.video, self.cache)
            self.assertIsNotNone(first)
            self.assertEqual(thumbnailer.ensure_thumbnail(self.video, self.cache), first)
            self.assertEqual(extract.call_count, 1)
            alias = self.base / "cache" / ".." / self.video.name
            self.assertEqual(thumbnailer.cache_key(alias), thumbnailer.cache_key(self.video))
            self.video.write_bytes(b"larger replacement fixture")
            second = thumbnailer.ensure_thumbnail(self.video, self.cache)
            self.assertNotEqual(first, second)
            info = self.video.stat()
            os.utime(self.video, ns=(info.st_atime_ns, info.st_mtime_ns + 1000000000))
            third = thumbnailer.ensure_thumbnail(self.video, self.cache)
            self.assertNotEqual(second, third)
            other = self.base / "another.mp4"
            other.write_bytes(self.video.read_bytes())
            self.assertNotEqual(thumbnailer.cache_key(other), thumbnailer.cache_key(self.video))
            self.assertEqual(extract.call_count, 3)
        with Image.open(first) as actual:
            self.assertEqual(actual.format, "PNG")
            self.assertEqual(actual.size, (320, 180))

    def test_missing_corrupt_cache_or_extraction_error_is_safe(self):
        with patch("thumbnailer._extract_thumbnail", return_value=None):
            self.assertIsNone(thumbnailer.ensure_thumbnail(self.video, self.cache))
        with patch("thumbnailer._extract_thumbnail", side_effect=RuntimeError("codec unavailable")):
            self.assertIsNone(thumbnailer.ensure_thumbnail(self.video, self.cache))
        with patch("thumbnailer._extract_thumbnail", side_effect=lambda path: self.frame()):
            cached = thumbnailer.ensure_thumbnail(self.video, self.cache)
            cached.write_bytes(b"bad PNG")
            self.assertEqual(thumbnailer.ensure_thumbnail(self.video, self.cache), cached)
            with Image.open(cached) as actual:
                self.assertEqual(actual.size, (320, 180))
        self.video.unlink()
        self.assertIsNone(thumbnailer.ensure_thumbnail(self.video, self.cache))

    def test_black_frame_rejected_and_optional_ffmpeg_attempted(self):
        with patch("thumbnailer._shell_thumbnail", return_value=Image.new("RGB", (80, 80))), \
             patch("thumbnailer._ffmpeg_thumbnail", return_value=None) as fallback:
            self.assertIsNone(thumbnailer.ensure_thumbnail(self.video, self.cache))
            fallback.assert_called_once()
        self.assertFalse(self.cache.exists())

    def test_source_change_during_extraction_does_not_cache_stale_frame(self):
        def extract(path):
            path.write_bytes(b"changed while reading")
            return self.frame()
        with patch("thumbnailer._extract_thumbnail", side_effect=extract):
            self.assertIsNone(thumbnailer.ensure_thumbnail(self.video, self.cache))
        self.assertFalse(self.cache.exists())


if __name__ == "__main__":
    unittest.main()
