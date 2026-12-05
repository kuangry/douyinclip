"""Stage and validate a release before replacing the previous package."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import shutil
import tempfile
import uuid
import zipfile

ROOT = Path(__file__).resolve().parent
SOURCE_FILES = (
    "app.py", "douyin_core.py", "gallery.py", "video_library.py", "thumbnailer.py", "ui_theme.py", "themes.py", "theme_picker.py", "media_engine.py", "player_view.py", "fullscreen_controls.py",
    "test_core.py", "test_app.py", "test_package.py", "test_library.py", "test_gallery.py", "test_theme.py", "test_styles.py", "test_media_engine.py", "test_player.py",
    "prepare_assets.py", "requirements.txt", "requirements-build.txt",
    "启动源码版.cmd", "README.md", "THIRD_PARTY_NOTICES.md", "LICENSE",
    "package_release.py",
)
NOTICE_FILES = ("README.md", "THIRD_PARTY_NOTICES.md", "LICENSE")


def sha256(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def package_release(root: Path = ROOT) -> dict[str, object]:
    root = root.resolve()
    executable = root / "dist" / "抖音视频提取.exe"
    if not executable.is_file():
        raise ValueError("请先构建 dist/抖音视频提取.exe；不会用旧程序替代新构建。")
    required = [root / name for name in SOURCE_FILES]
    required.extend(root / name for name in ("assets/app.ico", "licenses/Python-LICENSE.txt", "licenses/Pillow-LICENSE.txt"))
    for path in required:
        if not path.is_file():
            raise ValueError(f"发布所需文件缺失：{path.name}")
    if any((root / name).stat().st_mtime_ns > executable.stat().st_mtime_ns
           for name in ("app.py", "douyin_core.py", "gallery.py", "video_library.py", "thumbnailer.py", "ui_theme.py", "themes.py", "theme_picker.py", "media_engine.py", "player_view.py", "fullscreen_controls.py")):
        raise ValueError("可执行程序早于当前源码，请重新构建后再发布。")

    release = root / "发布版"
    archive = root / "抖音视频提取_Windows.zip"
    if release.is_symlink():
        raise ValueError("发布版目录不能是符号链接。")
    with tempfile.TemporaryDirectory(prefix=".release-stage-", dir=root) as temporary:
        stage = Path(temporary)
        payload = stage / "抖音视频提取"
        source = payload / "源码"
        source.mkdir(parents=True)
        shutil.copy2(executable, payload / executable.name)
        for name in NOTICE_FILES:
            shutil.copy2(root / name, payload / name)
        for name in SOURCE_FILES:
            shutil.copy2(root / name, source / name)
        for dirname in ("assets", "licenses"):
            for base in (payload, source):
                shutil.copytree(root / dirname, base / dirname)
        checksums = [f"{sha256(path)}  {path.relative_to(payload).as_posix()}"
                     for path in sorted(payload.rglob("*")) if path.is_file()]
        (payload / "SHA256.txt").write_text("\n".join(checksums) + "\n", encoding="utf-8")

        staged_zip = stage / archive.name
        with zipfile.ZipFile(staged_zip, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as package:
            for path in sorted(payload.rglob("*")):
                if path.is_file():
                    package.write(path, Path("抖音视频提取") / path.relative_to(payload))
        with zipfile.ZipFile(staged_zip) as package:
            corrupt = package.testzip()
            if corrupt:
                raise ValueError(f"压缩包校验失败：{corrupt}")
        archive_checksum = sha256(staged_zip)

        # All copying and ZIP validation has succeeded. Keep the previous
        # release available until the new directory has been installed.
        backup = root / f".release-backup-{uuid.uuid4().hex}"
        had_previous = release.exists()
        if had_previous:
            release.rename(backup)
        try:
            payload.rename(release)
        except OSError:
            if had_previous:
                backup.rename(release)
            raise
        staged_zip.replace(archive)
        sidecar = archive.with_suffix(archive.suffix + ".sha256")
        sidecar.write_text(f"{archive_checksum}  {archive.name}\n", encoding="utf-8")
        if had_previous:
            shutil.rmtree(backup)

    final_executable = release / executable.name
    return {"exe": str(final_executable), "exe_bytes": final_executable.stat().st_size,
            "zip": str(archive), "zip_bytes": archive.stat().st_size,
            "sha256": sha256(final_executable), "zip_sha256": archive_checksum}


def main() -> int:
    try:
        result = package_release()
    except (OSError, ValueError) as error:
        print(f"打包失败：{error}")
        return 1
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
