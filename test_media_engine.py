"""Engine regression tests; real native playback uses DOUYINCLIP_TEST_VIDEO.

No fixture is downloaded or modified. Set DOUYINCLIP_TEST_HWND to a live window
handle owned by a separately running GUI for the optional native test.
"""
from dataclasses import FrozenInstanceError
import os
from pathlib import Path
import tempfile
import time
import unittest

from media_engine import FramePacket, PlaybackEngine, PlaybackState


class MediaEngineTests(unittest.TestCase):
    def wait_for(self, engine, predicate, timeout=9):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            state = engine.snapshot()
            if predicate(state):
                return state
            time.sleep(.025)
        self.fail(f'Playback state timed out: {engine.snapshot()}')

    def test_immutable_public_packets(self):
        with self.assertRaises(FrozenInstanceError):
            PlaybackState().status = 'playing'
        self.assertEqual(FramePacket(1, 1, b'abc', 0).pixels, b'abc')

    def test_missing_local_file_reports_friendly_error(self):
        with tempfile.TemporaryDirectory() as directory:
            engine = PlaybackEngine(Path(directory) / 'missing.mp4', window_id=1)
            self.assertTrue(engine.wait_closed())
            self.assertEqual(engine.snapshot().status, 'error')
            self.assertIn('不存在', engine.snapshot().error)
            self.assertIsNone(engine.pop_frame())

    def test_url_is_rejected(self):
        engine = PlaybackEngine('https://example.invalid/video.mp4', window_id=1)
        self.assertTrue(engine.wait_closed())
        self.assertEqual(engine.snapshot().status, 'error')

    def test_close_and_commands_after_close_are_harmless(self):
        with tempfile.TemporaryDirectory() as directory:
            engine = PlaybackEngine(Path(directory) / 'missing.mp4', window_id=1)
            engine.close()
            self.assertTrue(engine.wait_closed())
            before = engine.snapshot()
            engine.seek(20)
            engine.set_paused(False)
            engine.set_volume(.2)
            engine.set_muted(True)
            engine.set_output_size(100, 100)
            self.assertEqual(engine.snapshot(), before)
            self.assertFalse(engine.alive)

    @unittest.skipUnless(os.name == 'nt', 'Windows Media Foundation required')
    def test_corrupt_file_reports_error(self):
        # A nonzero invalid HWND can itself fail startup; both are friendly errors.
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'broken.mp4'
            path.write_bytes(b'not a video')
            engine = PlaybackEngine(path, window_id=1)
            try:
                state = self.wait_for(engine, lambda state: state.status == 'error')
                self.assertTrue(state.error)
            finally:
                engine.close()
                self.assertTrue(engine.wait_closed())

    @unittest.skipUnless(os.name == 'nt' and os.environ.get('DOUYINCLIP_TEST_VIDEO')
                         and os.environ.get('DOUYINCLIP_TEST_HWND'),
                         'Requires a local fixture and live external HWND')
    def test_real_native_playback(self):
        engine = PlaybackEngine(Path(os.environ['DOUYINCLIP_TEST_VIDEO']),
                                window_id=int(os.environ['DOUYINCLIP_TEST_HWND']), volume=0)
        try:
            initial = self.wait_for(engine, lambda s: s.status == 'playing' and s.position > .2)
            self.assertGreater(initial.duration, 0)
            self.assertGreater(initial.video_size[0], 0)
            engine.set_paused(True)
            self.wait_for(engine, lambda s: s.status == 'paused')
            time.sleep(.15)
            position = engine.snapshot().position
            time.sleep(.2)
            self.assertAlmostEqual(engine.snapshot().position, position, delta=.06)
            target = min(initial.duration / 2, 5.)
            engine.seek(target)
            self.wait_for(engine, lambda s: abs(s.position - target) < .3)
            engine.set_volume(.3)
            engine.set_muted(True)
            self.wait_for(engine, lambda s: s.muted and s.volume == .3)
            engine.set_muted(False)
            engine.set_paused(False)
            self.wait_for(engine, lambda s: s.status == 'playing' and s.position > target + .2)
            engine.seek(max(0., initial.duration - .4))
            self.wait_for(engine, lambda s: s.status == 'ended', 3)
            engine.set_paused(False)
            self.wait_for(engine, lambda s: s.status == 'playing' and s.position < 2, 3)
        finally:
            engine.close()
            self.assertTrue(engine.wait_closed())


if __name__ == '__main__':
    unittest.main()
