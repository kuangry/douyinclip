"""Extract real video thumbnails with Windows Shell, then optional local ffmpeg.

This module never imports Tk, installs codecs or accesses the network. A missing
codec or unavailable thumbnail returns None for the GUI's own placeholder.
"""
from __future__ import annotations

import ctypes
from ctypes import wintypes
import hashlib
import io
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import uuid

_CACHE_LOCK = threading.RLock()
_SIZE = 512


def cache_key(path: Path) -> str:
    source = Path(path).expanduser().resolve(strict=False)
    info = source.stat()
    identity = f"v1\0{os.path.normcase(str(source))}\0{info.st_size}\0{info.st_mtime_ns}"
    return hashlib.sha256(identity.encode("utf-8", errors="surrogatepass")).hexdigest()


def _usable(image) -> bool:
    if image.width < 16 or image.height < 16:
        return False
    # Do not publish an unavailable decoder's all-black buffer as a real cover.
    return max(upper for _lower, upper in image.convert("RGB").getextrema()) > 12


def _shell_thumbnail(path: Path):
    """Return a Pillow image from IShellItemImageFactory; all OS handles are owned here."""
    if os.name != "nt":
        return None
    from PIL import Image

    class GUID(ctypes.Structure):
        _fields_ = [("Data1", wintypes.DWORD), ("Data2", wintypes.WORD),
                    ("Data3", wintypes.WORD), ("Data4", ctypes.c_ubyte * 8)]

    class SIZE(ctypes.Structure):
        _fields_ = [("cx", wintypes.LONG), ("cy", wintypes.LONG)]

    class BITMAP(ctypes.Structure):
        _fields_ = [("bmType", wintypes.LONG), ("bmWidth", wintypes.LONG),
                    ("bmHeight", wintypes.LONG), ("bmWidthBytes", wintypes.LONG),
                    ("bmPlanes", wintypes.WORD), ("bmBitsPixel", wintypes.WORD),
                    ("bmBits", ctypes.c_void_p)]

    class BITMAPINFOHEADER(ctypes.Structure):
        _fields_ = [("biSize", wintypes.DWORD), ("biWidth", wintypes.LONG),
                    ("biHeight", wintypes.LONG), ("biPlanes", wintypes.WORD),
                    ("biBitCount", wintypes.WORD), ("biCompression", wintypes.DWORD),
                    ("biSizeImage", wintypes.DWORD), ("biXPelsPerMeter", wintypes.LONG),
                    ("biYPelsPerMeter", wintypes.LONG), ("biClrUsed", wintypes.DWORD),
                    ("biClrImportant", wintypes.DWORD)]

    class BITMAPINFO(ctypes.Structure):
        _fields_ = [("bmiHeader", BITMAPINFOHEADER), ("bmiColors", wintypes.DWORD * 3)]

    ole32 = ctypes.OleDLL("ole32")
    shell32 = ctypes.WinDLL("shell32")
    gdi32 = ctypes.WinDLL("gdi32")
    user32 = ctypes.WinDLL("user32")
    ole32.CoInitializeEx.argtypes = [ctypes.c_void_p, wintypes.DWORD]
    ole32.CoInitializeEx.restype = ctypes.c_long
    ole32.CoUninitialize.argtypes = []
    shell32.SHCreateItemFromParsingName.argtypes = [wintypes.LPCWSTR, ctypes.c_void_p,
                                                   ctypes.POINTER(GUID), ctypes.POINTER(ctypes.c_void_p)]
    shell32.SHCreateItemFromParsingName.restype = ctypes.c_long
    gdi32.GetObjectW.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p]
    gdi32.GetObjectW.restype = ctypes.c_int
    gdi32.GetDIBits.argtypes = [wintypes.HDC, wintypes.HBITMAP, wintypes.UINT, wintypes.UINT,
                               ctypes.c_void_p, ctypes.POINTER(BITMAPINFO), wintypes.UINT]
    gdi32.GetDIBits.restype = ctypes.c_int
    gdi32.DeleteObject.argtypes = [wintypes.HANDLE]
    gdi32.DeleteObject.restype = wintypes.BOOL
    user32.GetDC.argtypes = [wintypes.HWND]
    user32.GetDC.restype = wintypes.HDC
    user32.ReleaseDC.argtypes = [wintypes.HWND, wintypes.HDC]
    user32.ReleaseDC.restype = ctypes.c_int
    factory = ctypes.c_void_p()
    bitmap = wintypes.HBITMAP()
    dc = None
    initialized = False
    release = None
    try:
        try:
            hr = ole32.CoInitializeEx(None, 2)  # worker's own apartment
            initialized = hr >= 0
        except OSError as error:
            # A caller may already have initialized this worker as MTA.
            if getattr(error, "winerror", None) not in (-2147417850, 0x80010106):
                return None
        iid = GUID.from_buffer_copy(uuid.UUID("bcc18b79-ba16-442f-80c4-8a59c30c463b").bytes_le)
        if shell32.SHCreateItemFromParsingName(str(path), None, ctypes.byref(iid), ctypes.byref(factory)) < 0:
            return None
        table = ctypes.cast(factory, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
        release = ctypes.WINFUNCTYPE(wintypes.ULONG, ctypes.c_void_p)(table[2])
        get_image = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, SIZE,
                                      wintypes.UINT, ctypes.POINTER(wintypes.HBITMAP))(table[3])
        # SIIGBF_THUMBNAILONLY (0x8) explicitly prevents generic file icons.
        if get_image(factory, SIZE(_SIZE, _SIZE), 0x8 | 0x1, ctypes.byref(bitmap)) < 0 or not bitmap:
            return None
        description = BITMAP()
        if not gdi32.GetObjectW(bitmap, ctypes.sizeof(description), ctypes.byref(description)):
            return None
        width, height = description.bmWidth, abs(description.bmHeight)
        if not (16 <= width <= 4096 and 16 <= height <= 4096):
            return None
        header = BITMAPINFO()
        header.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        header.bmiHeader.biWidth = width
        header.bmiHeader.biHeight = -height  # top-down BGRX pixels
        header.bmiHeader.biPlanes = 1
        header.bmiHeader.biBitCount = 32
        buffer = ctypes.create_string_buffer(width * height * 4)
        dc = user32.GetDC(None)
        if not dc or gdi32.GetDIBits(dc, bitmap, 0, height, buffer, ctypes.byref(header), 0) != height:
            return None
        return Image.frombytes("RGB", (width, height), buffer.raw, "raw", "BGRX")
    except (OSError, ValueError, AttributeError):
        return None
    finally:
        if dc:
            user32.ReleaseDC(None, dc)
        if bitmap:
            gdi32.DeleteObject(bitmap)
        if factory and release is not None:
            release(factory)
        if initialized:
            ole32.CoUninitialize()


def _ffmpeg_thumbnail(path: Path):
    executable = shutil.which("ffmpeg")
    if executable is None:
        return None
    from PIL import Image
    try:
        result = subprocess.run(
            [executable, "-nostdin", "-v", "error", "-ss", "0.5", "-i", str(path),
             "-frames:v", "1", "-vf", f"scale={_SIZE}:{_SIZE}:force_original_aspect_ratio=decrease",
             "-f", "image2pipe", "-vcodec", "png", "pipe:1"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=5, check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if result.returncode == 0 and result.stdout:
            with Image.open(io.BytesIO(result.stdout)) as source:
                return source.convert("RGB")
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    return None


def _extract_thumbnail(path: Path):
    for extractor in (_shell_thumbnail, _ffmpeg_thumbnail):
        image = extractor(path)
        if image is not None:
            if _usable(image):
                return image
            image.close()
    return None


def ensure_thumbnail(path: Path, cache_dir: Path) -> Path | None:
    """Get a PNG cached by absolute source path, byte size and nanosecond mtime."""
    image = None
    temporary = None
    try:
        from PIL import Image
        path = Path(path).expanduser().resolve(strict=False)
        if not path.is_file():
            return None
        key = cache_key(path)
        destination = Path(cache_dir) / f"{key}.png"
        with _CACHE_LOCK:
            if destination.is_file() and destination.stat().st_size <= 20 * 1024 * 1024:
                try:
                    with Image.open(destination) as cached:
                        cached.load()
                        if cached.format == "PNG" and _usable(cached):
                            return destination
                except (OSError, ValueError):
                    pass
            image = _extract_thumbnail(path)
            if image is None:
                return None
            image.thumbnail((_SIZE, _SIZE))
            # Avoid binding a frame to stale stats if the media changes during extraction.
            if cache_key(path) != key:
                return None
            destination.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.NamedTemporaryFile(dir=destination.parent, prefix=".cover-",
                                             suffix=".tmp", delete=False) as stream:
                temporary = Path(stream.name)
                image.convert("RGB").save(stream, format="PNG")
            os.replace(temporary, destination)
            return destination
    except Exception:
        return None
    finally:
        if image is not None:
            image.close()
        if temporary is not None:
            try:
                temporary.unlink(missing_ok=True)
            except OSError:
                pass
