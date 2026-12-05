"""Local Windows Media Foundation playback; all COM calls belong to one worker.

The native renderer paints into the supplied HWND. No Tk calls occur here.
"""
from __future__ import annotations

import ctypes as C
from ctypes import wintypes as W
from dataclasses import dataclass, replace
import math
from pathlib import Path
import queue
import threading
import time


@dataclass(frozen=True)
class FramePacket:
    width: int
    height: int
    pixels: bytes
    pts: float


@dataclass(frozen=True)
class PlaybackState:
    status: str = 'opening'
    position: float = 0.
    duration: float = 0.
    paused: bool = False
    volume: float = .65
    muted: bool = False
    error: str = ''
    video_size: tuple[int, int] = (0, 0)


class _GUID(C.Structure):
    _fields_ = [('a', W.DWORD), ('b', W.WORD), ('c', W.WORD), ('d', C.c_ubyte * 8)]


class _Value(C.Union):
    _fields_ = [('i64', C.c_longlong), ('raw', C.c_byte * 16)]


class _Prop(C.Structure):
    _anonymous_ = ('value',)
    _fields_ = [('vt', W.WORD), ('r1', W.WORD), ('r2', W.WORD),
                ('r3', W.WORD), ('value', _Value)]


class _Size(C.Structure):
    _fields_ = [('cx', W.LONG), ('cy', W.LONG)]


class _EventHeader(C.Structure):
    _fields_ = [('kind', C.c_int), ('result', C.c_long), ('player', C.c_void_p),
                ('state', C.c_int), ('properties', C.c_void_p)]


def _number(value: float, default: float = 0.) -> float:
    try:
        value = float(value)
        return value if math.isfinite(value) else default
    except (ValueError, TypeError, OverflowError):
        return default


class PlaybackEngine:
    """An asynchronous native player. Keep HWND alive until ``alive`` is false."""
    native = True

    def __init__(self, path: Path, *, window_id: int, volume: float = .65,
                 paused: bool = False):
        self._path = path
        self._window_id = int(window_id)
        self._lock = threading.Lock()
        self._state = PlaybackState(volume=min(1., max(0., _number(volume, .65))),
                                    paused=bool(paused))
        self._commands: dict[str, object] = {}
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._closed = threading.Event()
        self._thread = threading.Thread(target=self._run, name='DouyinClip-media', daemon=True)
        self._thread.start()

    def snapshot(self) -> PlaybackState:
        with self._lock:
            return self._state

    def pop_frame(self) -> FramePacket | None:
        return None  # The Windows video renderer owns presentation and aspect fit.

    def _publish(self, **changes) -> None:
        with self._lock:
            self._state = replace(self._state, **changes)

    def _command(self, name: str, value: object) -> None:
        with self._lock:
            if self._stop.is_set() or self._closed.is_set():
                return
            self._commands[name] = value
        self._wake.set()

    def set_paused(self, paused: bool) -> None:
        self._command('paused', bool(paused))

    def seek(self, seconds: float) -> None:
        self._command('seek', max(0., _number(seconds)))

    def set_volume(self, volume: float) -> None:
        self._command('volume', min(1., max(0., _number(volume))))

    def set_muted(self, muted: bool) -> None:
        self._command('muted', bool(muted))

    def set_output_size(self, width: int, height: int) -> None:
        if width >= 32 and height >= 32:
            self._command('resize', True)

    def close(self) -> None:
        self._stop.set()
        self._wake.set()

    def wait_closed(self, timeout: float = 3) -> bool:
        self._thread.join(max(0., _number(timeout, 3.)))
        return not self._thread.is_alive()

    @property
    def alive(self) -> bool:
        return self._thread.is_alive()

    def _run(self) -> None:
        player = C.c_void_p()
        item = C.c_void_p()
        ole = None
        initialized = False
        callbacks = queue.SimpleQueue()
        callback_refs = None

        def check(result, operation):
            if result < 0:
                raise OSError(f'{operation}: HRESULT 0x{result & 0xffffffff:08X}')
            return result

        def call(index, types=(), args=()):
            table = C.cast(player, C.POINTER(C.POINTER(C.c_void_p))).contents
            method = C.WINFUNCTYPE(C.c_long, C.c_void_p, *types)(table[index])
            return check(method(player, *args), f'MFPlay[{index}]')

        def release(pointer):
            if pointer:
                table = C.cast(pointer, C.POINTER(C.POINTER(C.c_void_p))).contents
                C.WINFUNCTYPE(W.ULONG, C.c_void_p)(table[2])(pointer)

        zero = _GUID()

        def seconds(index):
            value = _Prop()
            call(index, (C.POINTER(_GUID), C.POINTER(_Prop)),
                 (C.byref(zero), C.byref(value)))
            return max(0., _number(value.i64 / 10_000_000))

        def seek_to(target):
            value = _Prop()
            value.vt = 20  # VT_I8, presentation time in 100 ns units.
            value.i64 = int(target * 10_000_000)
            call(7, (C.POINTER(_GUID), C.POINTER(_Prop)),
                 (C.byref(zero), C.byref(value)))

        try:
            if not isinstance(self._path, Path) or not self._path.is_file():
                raise ValueError('视频文件不存在，请重新下载后播放。')
            if not self._window_id:
                raise ValueError('播放器窗口尚未准备好。')
            if self._stop.is_set():
                return
            if not hasattr(C, 'WinDLL'):
                raise ValueError('内置播放器需要 Windows 10 或更高版本。')
            ole = C.WinDLL('ole32')
            ole.CoInitializeEx.argtypes = [C.c_void_p, W.DWORD]
            ole.CoInitializeEx.restype = C.c_long
            check(ole.CoInitializeEx(None, 0), 'CoInitializeEx')  # MTA
            initialized = True
            # MFPlay callbacks can arrive on native threads: queue data only.
            query_type = C.WINFUNCTYPE(C.c_long, C.c_void_p, C.c_void_p, C.POINTER(C.c_void_p))
            ref_type = C.WINFUNCTYPE(W.ULONG, C.c_void_p)
            event_type = C.WINFUNCTYPE(None, C.c_void_p, C.POINTER(_EventHeader))
            def query(this, iid, out):
                out[0] = None
                requested = C.string_at(iid, 16)
                import uuid
                if requested in (uuid.UUID('00000000-0000-0000-C000-000000000046').bytes_le,
                                 uuid.UUID('766C8FFB-5FDB-4FEA-A28D-B912996F51BD').bytes_le):
                    out[0] = this
                    return 0
                return -2147467262  # E_NOINTERFACE
            def event(this, header):
                if header:
                    callbacks.put((header.contents.kind, header.contents.result))
                    self._wake.set()
            query_cb = query_type(query)
            add_cb = ref_type(lambda this: 2)
            release_cb = ref_type(lambda this: 1)
            event_cb = event_type(event)
            table = (C.c_void_p * 4)(*[C.cast(cb, C.c_void_p).value for cb in
                                     (query_cb, add_cb, release_cb, event_cb)])
            callback_object = (C.c_void_p * 1)(C.cast(table, C.c_void_p).value)
            callback_refs = (query_cb, add_cb, release_cb, event_cb, table, callback_object)
            mf = C.WinDLL('mfplay')
            mf.MFPCreateMediaPlayer.argtypes = [W.LPCWSTR, W.BOOL, W.DWORD, C.c_void_p,
                                               W.HWND, C.POINTER(C.c_void_p)]
            mf.MFPCreateMediaPlayer.restype = C.c_long
            # MFP_OPTION_FREE_THREADED_CALLBACK: the worker has no window message pump.
            check(mf.MFPCreateMediaPlayer(None, False, 1, C.cast(callback_object, C.c_void_p),
                                         self._window_id, C.byref(player)), 'MFPCreateMediaPlayer')
            opened = time.monotonic()
            call(14, (W.LPCWSTR, W.BOOL, C.c_size_t, C.POINTER(C.c_void_p)),
                 (str(self._path.resolve()), True, 0, C.byref(item)))
            call(16, (C.c_void_p,), (item,))
            ready = False
            while not self._stop.is_set():
                self._wake.clear()
                ended_event = False
                while not callbacks.empty():
                    kind, result = callbacks.get_nowait()
                    check(result, '媒体或音频设备')
                    ended_event |= kind == 11  # MFP_EVENT_TYPE_PLAYBACK_ENDED
                native_state = W.DWORD()
                call(13, (C.POINTER(W.DWORD),), (C.byref(native_state),))
                if not ready:
                    if native_state.value == 0:
                        if time.monotonic() - opened > 8:
                            raise ValueError('打开视频超时，请检查视频文件是否完整。')
                        self._wake.wait(.05)
                        continue
                    size, aspect = _Size(), _Size()
                    call(25, (C.POINTER(_Size), C.POINTER(_Size)),
                         (C.byref(size), C.byref(aspect)))
                    if size.cx <= 0 or size.cy <= 0:
                        raise ValueError('此文件没有可播放的视频画面。')
                    state = self.snapshot()
                    call(29, (W.DWORD,), (0,))  # The Tk viewport fits this HWND to the source aspect ratio.
                    call(20, (C.c_float,), (state.volume,))
                    call(4 if state.paused else 3)
                    self._publish(duration=seconds(9), video_size=(size.cx, size.cy),
                                  status='paused' if state.paused else 'playing')
                    ready = True
                with self._lock:
                    commands, self._commands = self._commands, {}
                state = self.snapshot()
                if 'seek' in commands:
                    target = min(float(commands['seek']), state.duration) if state.duration else 0.
                    seek_to(target)
                    self._publish(position=target, status='paused' if state.paused else 'playing')
                if 'paused' in commands:
                    paused = bool(commands['paused'])
                    if not paused and self.snapshot().status == 'ended':
                        seek_to(0.)
                        self._publish(position=0.)
                    call(4 if paused else 3)
                    self._publish(paused=paused, status='paused' if paused else 'playing')
                if 'volume' in commands:
                    call(20, (C.c_float,), (commands['volume'],))
                    self._publish(volume=commands['volume'])
                if 'muted' in commands:
                    call(24, (W.BOOL,), (commands['muted'],))
                    actual_mute = W.BOOL()
                    call(23, (C.POINTER(W.BOOL),), (C.byref(actual_mute),))
                    self._publish(muted=bool(actual_mute.value))
                if 'resize' in commands:
                    call(29, (W.DWORD,), (0,))
                    call(32)
                state = self.snapshot()
                position = seconds(8)
                position = min(position, state.duration) if state.duration else position
                if ended_event and 'seek' not in commands and 'paused' not in commands:
                    self._publish(status='ended', paused=False,
                                  position=state.duration or position)
                elif state.status != 'ended':
                    self._publish(position=position)
                self._wake.wait(.05)
        except Exception as exc:
            if not self._stop.is_set():
                message = str(exc)
                if not isinstance(exc, ValueError):
                    message = '无法播放此视频，请检查文件是否完整、系统是否支持此编码，以及音频输出设备是否可用。'
                self._publish(status='error', error=message)
        finally:
            if player:
                try:
                    call(38)
                except Exception:
                    pass
                release(player)
            release(item)
            if initialized:
                ole.CoUninitialize()
            callback_refs = None
            with self._lock:
                self._commands.clear()
                if self._stop.is_set():
                    self._state = replace(self._state, status='closed')
            self._closed.set()
