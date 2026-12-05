"""Real Tk tests for playback routing, controls, aspect ratio and theme state."""
from dataclasses import dataclass, replace
from pathlib import Path
import tempfile
import tkinter as tk
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import app
import ui_theme as ui


@dataclass(frozen=True)
class State:
    status: str = 'playing'
    position: float = 2.
    duration: float = 20.
    paused: bool = False
    volume: float = .65
    muted: bool = False
    error: str = ''
    video_size: tuple[int, int] = (60, 100)


class OfflineEngine:
    def __init__(self, path, *, window_id=None, volume=.65, paused=False):
        self.path = path
        self.state = State(volume=volume, paused=paused)
        self.alive = True
        self.sent = False
        self.output_size = None
    def snapshot(self):
        return self.state
    def pop_frame(self):
        if self.sent:
            return None
        self.sent = True
        return SimpleNamespace(width=60, height=100, pixels=b'\x50\x80\xA0' * 6000, pts=2.)
    def set_paused(self, value):
        self.state = replace(self.state, paused=value, status='paused' if value else 'playing')
    def seek(self, value):
        self.state = replace(self.state, position=max(0, min(20, value)))
    def set_volume(self, value):
        self.state = replace(self.state, volume=value)
    def set_muted(self, value):
        self.state = replace(self.state, muted=value)
    def set_output_size(self, width, height):
        self.output_size = (width, height)
    def close(self):
        self.alive = False
        self.state = replace(self.state, status='closed')


class EmbeddedPlayerTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = tk.Tk()
        self.root.withdraw()
        self.errors = []
        self.root.report_callback_exception = lambda *error: self.errors.append(error[1])
        self.thumbnail_patch = patch.object(app.VideoLibrary, 'thumbnail', return_value=None)
        self.thumbnail_patch.start()
        self.addCleanup(self.thumbnail_patch.stop)
        with patch.object(app, '_read_settings', return_value={}):
            self.gui = app.DouyinClipApp(self.root, persist_settings=False,
                                        library_dir=Path(self.temp.name) / 'index')
        self.root.geometry('1200x820')
        self.root.deiconify()
        self.root.update()
        self.engine_patch = patch('media_engine.PlaybackEngine', OfflineEngine)
        self.engine_patch.start()
        self.addCleanup(self.engine_patch.stop)
        self.path = Path(self.temp.name) / '中文视频.mp4'
        self.path.write_bytes(b'UI fixture; decoder replaced')
        self.addCleanup(self.cleanup)

    def cleanup(self):
        try:
            exists = self.root.winfo_exists()
        except tk.TclError:
            exists = False
        if exists:
            self.gui.close()
        for worker in (self.gui.gallery._worker, self.gui.gallery._thumbnail_worker):
            if worker is not None:
                worker.join(timeout=3)
                self.assertFalse(worker.is_alive(), 'Test library worker did not stop')
        if exists:
            try:
                self.root.update()
            except tk.TclError:
                pass
        ui.set_theme()
        self.assertEqual(self.errors, [])

    def open(self):
        self.gui.play_video(self.path, '内置播放验证')
        self.root.update()
        player = self.gui.player
        # Process one poll explicitly without leaving a duplicate scheduled timer.
        if player._poll_after is not None:
            player.after_cancel(player._poll_after)
            player._poll_after = None
        player._poll()
        self.root.update_idletasks()
        return player

    def test_cover_and_download_buttons_open_inside_application(self):
        entry = self.gui.library.record_download(self.path, title='本地视频')
        with patch('os.startfile') as external:
            self.gui.gallery.play(entry)
            self.assertEqual(self.gui._page, 'player')
            self.assertEqual(self.gui.player.engine.path, self.path)
            self.gui._return_from_player()
            self.gui._last_download = self.path
            self.gui.open_video()
            self.assertEqual(self.gui._page, 'player')
            external.assert_not_called()

    def test_pause_seek_volume_and_mute_control_active_engine(self):
        player = self.open()
        engine = player.engine
        player.toggle_pause()
        self.assertTrue(engine.snapshot().paused)
        player.toggle_pause()
        self.assertFalse(engine.snapshot().paused)
        player.seek(11.)
        self.assertEqual(engine.snapshot().position, 11.)
        player.set_volume(.2)
        player.toggle_mute()
        self.assertTrue(engine.snapshot().muted)
        player.set_volume(.7)
        self.assertFalse(engine.snapshot().muted)
        self.assertEqual(engine.snapshot().volume, .7)

    def test_dragging_timeline_seeks_on_release(self):
        player = self.open()
        width = player.timeline.winfo_width()
        middle = SimpleNamespace(x=width // 2)
        player._seek_start(middle)
        self.assertTrue(player._dragging)
        player._seek_end(middle)
        self.assertFalse(player._dragging)
        self.assertAlmostEqual(player.engine.snapshot().position, 10., delta=.1)

    def test_video_keeps_its_aspect_ratio(self):
        player = self.open()
        self.assertGreater(player.frames_displayed, 0)
        _, _, width, height = player.video_rect
        self.assertAlmostEqual(width / height, .6, delta=.005)
        self.assertLessEqual(width, player.screen.winfo_width())
        self.assertLessEqual(height, player.screen.winfo_height())

    def test_fullscreen_overlay_controls_pause_seek_and_volume(self):
        player = self.open()
        self.gui._toggle_player_fullscreen()
        self.root.update()
        overlay = player._fullscreen_controls
        overlay.update_playback(player.engine.snapshot())
        def click(x, y):
            overlay.canvas.event_generate("<ButtonPress-1>", x=round(x), y=y)
            overlay.canvas.event_generate("<ButtonRelease-1>", x=round(x), y=y)
            self.root.update()
            overlay.update_playback(player.engine.snapshot())
        click(38, 61)
        self.assertTrue(player.engine.snapshot().paused)
        click(24 + (overlay.winfo_width() - 48) * .5, 20)
        self.assertAlmostEqual(player.engine.snapshot().position, 10., delta=.1)
        click(overlay.winfo_width() - 192, 61)
        self.assertAlmostEqual(player.engine.snapshot().volume, .5, delta=.02)
        click(overlay.winfo_width() - 264, 61)
        self.assertTrue(player.engine.snapshot().muted)

    def test_fullscreen_escape_and_return_release_player(self):
        player = self.open()
        engine = player.engine
        self.gui._toggle_player_fullscreen()
        self.root.update()
        self.assertTrue(self.gui._player_fullscreen)
        self.assertFalse(self.gui.sidebar.winfo_ismapped())
        self.assertFalse(player.controls.winfo_ismapped())
        self.assertEqual(player.viewport.winfo_height(), self.root.winfo_height())
        self.assertEqual(player.viewport.winfo_width(), self.root.winfo_width())
        self.assertLess(float(player._fullscreen_controls.attributes("-alpha")), 1.)
        self.gui._player_key(SimpleNamespace(widget=player.screen, keysym='Escape', state=0))
        self.root.update()
        self.assertFalse(self.gui._player_fullscreen)
        self.assertIsNone(player._fullscreen_controls)
        self.assertTrue(player.controls.winfo_ismapped())
        self.assertEqual(self.gui._page, 'player')
        self.gui._player_key(SimpleNamespace(widget=player.screen, keysym='Escape', state=0))
        self.assertEqual(self.gui._page, 'library')
        self.assertFalse(engine.alive)

    def test_theme_switch_preserves_player_and_playback_position(self):
        player = self.open()
        engine = player.engine
        player.seek(7.)
        player.toggle_pause()
        self.gui.apply_theme('glass')
        self.root.update()
        self.assertIs(player.engine, engine)
        self.assertEqual(self.gui._page, 'player')
        self.assertEqual(engine.snapshot().position, 7.)
        self.assertTrue(engine.snapshot().paused)
        self.assertEqual(player.cget('bg'), ui.BG)

    def test_download_completion_does_not_interrupt_current_video(self):
        player = self.open()
        engine = player.engine
        self.gui._handle_message({'type': 'downloaded', 'path': self.path, 'catalogued': True})
        self.assertEqual(self.gui._page, 'player')
        self.assertIs(player.engine, engine)
        self.assertTrue(engine.alive)

    def test_navigation_and_application_close_stop_audio(self):
        player = self.open()
        old = player.engine
        self.gui.show_page('download')
        self.assertFalse(old.alive)
        self.gui.play_video(self.path)
        current = player.engine
        self.gui.close()
        self.assertFalse(current.alive)


if __name__ == '__main__':
    unittest.main(verbosity=2)
