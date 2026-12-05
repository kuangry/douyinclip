"""Offline release packaging regressions with disposable project directories."""
import os
from pathlib import Path
import tempfile
import unittest
import zipfile

from package_release import SOURCE_FILES, package_release, sha256


class PackageTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        for name in SOURCE_FILES:
            (self.root / name).write_text(f"fixture: {name}", encoding="utf-8")
        for name in ("assets/app.ico", "licenses/Python-LICENSE.txt", "licenses/Pillow-LICENSE.txt"):
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"fixture")
        self.exe = self.root / "dist" / "抖音视频提取.exe"
        self.exe.parent.mkdir()
        self.exe.write_bytes(b"fixture executable")
        newest = max((self.root / name).stat().st_mtime_ns for name in SOURCE_FILES)
        os.utime(self.exe, ns=(newest + 2_000_000_000, newest + 2_000_000_000))

    def test_repeated_release_has_no_stale_files_and_hashes_match(self):
        package_release(self.root)
        stale = self.root / "发布版" / "obsolete.txt"
        stale.write_text("obsolete", encoding="utf-8")
        result = package_release(self.root)
        self.assertFalse(stale.exists())
        release = self.root / "发布版"
        for line in (release / "SHA256.txt").read_text(encoding="utf-8").splitlines():
            digest, name = line.split("  ", 1)
            self.assertEqual(sha256(release / name), digest)
        archive = Path(result["zip"])
        self.assertEqual(sha256(archive), result["zip_sha256"])
        self.assertTrue(archive.with_suffix(".zip.sha256").read_text(encoding="utf-8")
                        .startswith(result["zip_sha256"]))
        with zipfile.ZipFile(archive) as package:
            self.assertIsNone(package.testzip())
            self.assertIn("抖音视频提取/源码/test_app.py", package.namelist())
            self.assertNotIn("抖音视频提取/obsolete.txt", package.namelist())

    def test_missing_source_preserves_previous_release(self):
        package_release(self.root)
        before = (self.root / "发布版" / "SHA256.txt").read_bytes()
        (self.root / "app.py").unlink()
        with self.assertRaisesRegex(ValueError, "缺失"):
            package_release(self.root)
        self.assertEqual((self.root / "发布版" / "SHA256.txt").read_bytes(), before)

    def test_rejects_executable_older_than_source(self):
        older = (self.root / "app.py").stat().st_mtime_ns - 2_000_000_000
        os.utime(self.exe, ns=(older, older))
        with self.assertRaisesRegex(ValueError, "早于"):
            package_release(self.root)

    def test_does_not_fall_back_to_unverified_root_executable(self):
        self.exe.rename(self.root / self.exe.name)
        with self.assertRaisesRegex(ValueError, "构建"):
            package_release(self.root)


if __name__ == "__main__":
    unittest.main(verbosity=2)
