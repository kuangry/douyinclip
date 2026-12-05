"""Local-only video catalogue. No media is copied, modified or removed."""
from __future__ import annotations

from contextlib import contextmanager
from dataclasses import dataclass
import json
import math
import os
from pathlib import Path
import re
import stat
import tempfile
import threading
import time

from thumbnailer import ensure_thumbnail

VIDEO_EXTENSIONS = frozenset({".mp4", ".m4v", ".mov", ".mkv", ".avi", ".webm", ".wmv", ".flv", ".mpg", ".mpeg", ".3gp", ".ts", ".m2ts"})
_MAX_INDEX_BYTES = 8 * 1024 * 1024
_LOCKS: dict[str, threading.RLock] = {}
_LOCKS_GUARD = threading.Lock()


def _key(path: Path) -> str:
    return os.path.normcase(str(Path(path).expanduser().resolve(strict=False)))


def _number(value, default: float = 0) -> float:
    try:
        result = float(value)
        return result if math.isfinite(result) and result >= 0 else default
    except (ValueError, TypeError, OverflowError):
        return default


def _text(value, limit: int = 500) -> str:
    if not isinstance(value, str):
        return ""
    # Titles are display text, never an escape hatch for signed media URLs.
    return re.sub(r"https?://\S+", "", value).strip()[:limit]


def _record(value: dict) -> dict:
    """Whitelist disk fields; ignore foreign fields such as URLs and cookies."""
    video_id = value.get("video_id", "")
    if not isinstance(video_id, str) or not re.fullmatch(r"[\w-]{0,128}", video_id):
        video_id = ""
    return {
        "title": _text(value.get("title")),
        "author": _text(value.get("author"), 200),
        "duration": _number(value.get("duration")),
        "video_id": video_id,
        "added_at": _number(value.get("added_at")),
        "favorite": value.get("favorite") is True,
    }


def _excluded(path: Path, info: os.stat_result) -> bool:
    attributes = getattr(info, "st_file_attributes", 0)
    if path.name.startswith(".") or stat.S_ISLNK(info.st_mode) or attributes & 2:
        return True
    if not attributes & 0x400:  # FILE_ATTRIBUTE_REPARSE_POINT
        return False
    tag = getattr(info, "st_reparse_tag", 0)
    if tag & 0x20000000:  # Name surrogate: symlinks, junctions and mount points.
        return True
    # OneDrive CLOUD/CLOUD_1..F tags do not redirect to another directory.
    cloud = tag & 0xFFFF0FFF == 0x9000001A
    # Unknown directory reparse handlers remain conservative; ordinary reparse
    # files (including cloud placeholders) can be listed without reading bytes.
    return stat.S_ISDIR(info.st_mode) and not cloud


@dataclass(frozen=True)
class VideoEntry:
    path: Path
    title: str
    author: str = ""
    duration: float = 0
    collection: str = ""
    added_at: float = 0
    favorite: bool = False
    size: int = 0
    modified: float = 0

    @property
    def key(self) -> str:
        return _key(self.path)


class VideoLibrary:
    def __init__(self, data_dir: Path | None = None):
        if data_dir is None:
            base = os.environ.get("LOCALAPPDATA") if os.name == "nt" else None
            data_dir = (Path(base) if base else Path.home()) / "DouyinClip"
        self.data_dir = Path(_key(Path(data_dir)))
        self.cache_dir = self.data_dir / "thumbnails"
        self.index_path = self.data_dir / "library.json"
        with _LOCKS_GUARD:
            self._lock = _LOCKS.setdefault(_key(self.index_path), threading.RLock())

    @contextmanager
    def _write_lock(self):
        """Lock the whole read/modify/replace transaction across app processes."""
        with self._lock:
            self.data_dir.mkdir(parents=True, exist_ok=True)
            with (self.data_dir / "library.lock").open("a+b") as stream:
                # Windows byte-range locks may extend beyond EOF; leaving this
                # file empty avoids racing to initialize the byte being locked.
                if os.name == "nt":
                    import msvcrt

                    def acquire():
                        stream.seek(0)
                        msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)

                    def release():
                        stream.seek(0)
                        msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
                else:
                    import fcntl

                    def acquire():
                        fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)

                    def release():
                        fcntl.flock(stream.fileno(), fcntl.LOCK_UN)
                deadline = time.monotonic() + 5
                while True:
                    try:
                        acquire()
                        break
                    except OSError as error:
                        if time.monotonic() >= deadline:
                            raise OSError("视频库正被另一个应用实例使用，请稍后重试") from error
                        time.sleep(0.025)
                try:
                    yield
                finally:
                    release()

    def _read(self, *, strict: bool = False) -> dict[str, dict]:
        try:
            # Bound the read itself, including if another process replaces the file.
            with self.index_path.open("rb") as stream:
                raw = stream.read(_MAX_INDEX_BYTES + 1)
            if len(raw) > _MAX_INDEX_BYTES:
                raise ValueError("Video library index exceeds the size limit")
            value = json.loads(raw)
            if not isinstance(value, dict) or not isinstance(value.get("videos"), dict):
                raise ValueError("Invalid video library index")
            return {_key(Path(key)): _record(record)
                    for key, record in value["videos"].items()
                    if isinstance(key, str) and isinstance(record, dict)}
        except FileNotFoundError:
            return {}
        except (OSError, ValueError, UnicodeError, RecursionError) as error:
            if strict:
                raise OSError(f"无法读取视频库：{error}") from error
            return {}

    def _save(self, records: dict[str, dict]) -> None:
        payload = json.dumps({"version": 1, "videos": records}, ensure_ascii=False,
                             allow_nan=False, separators=(",", ":")).encode("utf-8")
        if len(payload) > _MAX_INDEX_BYTES:
            raise OSError("视频库已达到索引大小上限")
        self.data_dir.mkdir(parents=True, exist_ok=True)
        temporary = None
        try:
            with tempfile.NamedTemporaryFile(mode="wb", dir=self.data_dir,
                                             prefix=".library-", suffix=".tmp", delete=False) as stream:
                temporary = Path(stream.name)
                stream.write(payload)
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(temporary, self.index_path)
        finally:
            if temporary is not None:
                temporary.unlink(missing_ok=True)

    @staticmethod
    def _entry(path: Path, info: os.stat_result, metadata: dict, collection: str = "") -> VideoEntry:
        return VideoEntry(path=path, title=metadata.get("title") or path.stem,
                          author=metadata.get("author", ""), duration=_number(metadata.get("duration")),
                          collection=collection, added_at=_number(metadata.get("added_at")) or info.st_mtime,
                          favorite=metadata.get("favorite") is True, size=info.st_size,
                          modified=info.st_mtime)

    def scan(self, folder: Path, cancel_event: threading.Event | None = None) -> list[VideoEntry]:
        try:
            # The user selected this root explicitly: resolve its junction/symlink
            # once, then refuse redirecting links encountered below the target.
            root = Path(folder).expanduser().resolve(strict=True)
        except (OSError, RuntimeError, ValueError):
            return []
        with self._lock:
            records = self._read()
        found: dict[str, VideoEntry] = {}
        pending = [root]
        while pending:
            if cancel_event is not None and cancel_event.is_set():
                break
            directory = pending.pop()
            try:
                directory_info = directory.lstat()
                if not stat.S_ISDIR(directory_info.st_mode):
                    continue
                if directory != root and _excluded(directory, directory_info):
                    continue
                with os.scandir(directory) as children:
                    for child in children:
                        if cancel_event is not None and cancel_event.is_set():
                            break
                        path = Path(child.path)
                        try:
                            info = child.stat(follow_symlinks=False)
                            if _excluded(path, info):
                                continue
                            if stat.S_ISDIR(info.st_mode):
                                pending.append(path)
                            elif stat.S_ISREG(info.st_mode) and path.suffix.lower() in VIDEO_EXTENSIONS:
                                key = _key(path)
                                parent = path.parent.relative_to(root)
                                collection = str(parent) if parent.parts else ""
                                found[key] = self._entry(path, info, records.get(key, {}), collection)
                        except (OSError, ValueError):
                            continue
            except OSError:
                continue
        return sorted(found.values(), key=lambda entry: (entry.added_at, entry.modified, entry.key), reverse=True)

    def record_download(self, path: Path, *, title: str = "", author: str = "",
                        duration: float = 0, video_id: str = "") -> VideoEntry:
        path = Path(_key(Path(path)))
        info = path.stat()
        if not stat.S_ISREG(info.st_mode) or path.suffix.lower() not in VIDEO_EXTENSIONS:
            raise OSError("下载文件不是受支持的视频文件")
        with self._write_lock():
            records = self._read(strict=True)
            previous = records.get(_key(path), {})
            metadata = _record({"title": title or previous.get("title", ""),
                                "author": author or previous.get("author", ""),
                                "duration": _number(duration) or previous.get("duration", 0),
                                "video_id": video_id or previous.get("video_id", ""),
                                "added_at": previous.get("added_at") or time.time(),
                                "favorite": previous.get("favorite", False)})
            records[_key(path)] = metadata
            self._save(records)
        return self._entry(path, info, metadata)

    def set_favorite(self, path: Path, value: bool) -> None:
        path = Path(_key(Path(path)))
        info = path.stat()
        if not stat.S_ISREG(info.st_mode) or path.suffix.lower() not in VIDEO_EXTENSIONS:
            raise OSError("收藏文件不是受支持的视频文件")
        with self._write_lock():
            records = self._read(strict=True)
            metadata = _record(records.get(_key(path), {}))
            metadata["favorite"] = bool(value)
            metadata["added_at"] = metadata["added_at"] or info.st_mtime
            records[_key(path)] = metadata
            self._save(records)

    def thumbnail(self, entry: VideoEntry) -> Path | None:
        # Extraction and cache errors must not make a browsable local video disappear.
        try:
            return ensure_thumbnail(entry.path, self.cache_dir)
        except Exception:
            return None
