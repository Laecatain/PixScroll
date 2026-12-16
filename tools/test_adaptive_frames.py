"""Synthetic video captures and metrics; no model, codec, or local media required."""
import unittest
from dataclasses import dataclass, replace
from types import SimpleNamespace
from unittest.mock import Mock

from tools.adaptive_frames import adaptive_frames


@dataclass
class Frame:
    color: int
    sharpness: int = 40
    brightness: int = 100
    contrast: int = 25
    shape: tuple = (180, 320, 3)

    @property
    def size(self):
        return self.shape[0] * self.shape[1] * 3

    def mean(self):
        return self.brightness

    def std(self):
        return self.contrast

    def var(self):
        return self.sharpness


class Capture:
    def __init__(self, total=9000, fps=30, frames=None, seekable=True, opened=True):
        self.total, self.fps = total, fps
        self.frames = iter(frames) if frames is not None else None
        self.seekable, self.opened = seekable, opened
        self.seeks, self.reads, self.released = [], 0, False

    def get(self, prop):
        return {'total': self.total, 'fps': self.fps}[prop]

    def isOpened(self):
        return self.opened

    def set(self, prop, position):
        assert prop == 'position' and 0 <= position < self.total
        self.seeks.append(position)
        return self.seekable

    def read(self):
        self.reads += 1
        frame = next(self.frames, None) if self.frames is not None else Frame(self.reads * 10)
        return frame is not None, frame

    def release(self):
        self.released = True


def fake_cv(*captures):
    return SimpleNamespace(VideoCapture=Mock(side_effect=captures), CAP_PROP_FRAME_COUNT='total',
                           CAP_PROP_FPS='fps', CAP_PROP_POS_FRAMES='position', INTER_AREA=1,
                           COLOR_BGR2GRAY=2, CV_32F=3, NORM_L1=4,
                           resize=lambda f, size, interpolation: replace(f, shape=(*reversed(size), 3)),
                           cvtColor=lambda frame, code: frame, Laplacian=lambda gray, depth: gray,
                           norm=lambda a, b, code: abs(a.color - b.color) * a.size)


class AdaptiveFramesTest(unittest.TestCase):
    def test_duration_targets_and_protocol_caps(self):
        for seconds, goal in [(1, 1), (3, 2), (12, 3), (60, 4), (300, 5), (100000, 5)]:
            for cap in range(1, 6):
                with self.subTest(seconds=seconds, cap=cap):
                    capture = Capture(seconds * 30)
                    result = adaptive_frames(fake_cv(capture), 'mock.mp4', cap)
                    self.assertEqual(result.requested_frames, min(goal, cap))
                    self.assertEqual(len(list(result)), result.requested_frames)
                    self.assertLessEqual(capture.reads, 3 * cap)
                    self.assertEqual(capture.seeks, sorted(set(capture.seeks)))
                    self.assertTrue(capture.released)

    def test_invalid_cap_does_not_open_video(self):
        cv = fake_cv()
        for cap in [True, 0, 6, 1.5, '2', None]:
            with self.assertRaises(ValueError):
                adaptive_frames(cv, 'mock.mp4', cap)
        cv.VideoCapture.assert_not_called()

    def test_rejects_black_flat_blurry_and_similar_without_lowering_goal(self):
        frames = [Frame(10, brightness=2), Frame(30, contrast=1), Frame(50, sharpness=4),
                  Frame(80), Frame(90, sharpness=200), Frame(120),
                  Frame(90), Frame(91), Frame(94)]
        result = adaptive_frames(fake_cv(Capture(frames=frames)), 'mock.mp4', 3)
        self.assertEqual(result.requested_frames, 3)
        self.assertEqual([f.color for f in result], [90])

    def test_chooses_representatives_in_time_order_with_bounded_dimensions(self):
        frames = [Frame(i * 10, shape=(2160, 3840, 3)) for i in range(6)]
        result = adaptive_frames(fake_cv(Capture(frames=frames)), 'mock.mp4', 2)
        self.assertEqual([f.color for f in result], [10, 40])
        self.assertTrue(all(f.shape == (540, 960, 3) for f in result))

    def test_nonseekable_reopens_and_reads_bounded_prefix(self):
        first, second = Capture(seekable=False), Capture(seekable=False)
        sample = adaptive_frames(fake_cv(first, second), 'mock.mp4', 5)
        self.assertEqual(len(sample), 5)
        self.assertTrue(first.released and second.released)
        self.assertEqual(len(first.seeks), 1)
        self.assertEqual(second.seeks, [])
        self.assertLessEqual(first.reads + second.reads, 15)

    def test_unknown_length_and_one_frame_files(self):
        capture = Capture(float('nan'), frames=[Frame(10)])
        sample = adaptive_frames(fake_cv(capture), 'mock.mp4', 5)
        self.assertEqual((len(sample), sample.requested_frames), (1, 5))
        self.assertFalse(capture.seeks)
        single = Capture(1, fps=float('inf'))
        sample = adaptive_frames(fake_cv(single), 'mock.mp4', 5)
        self.assertEqual((len(sample), sample.requested_frames), (1, 1))
        self.assertEqual(single.reads, 1)

    def test_failed_reads_and_unopened_capture_are_released(self):
        first, second = Capture(frames=[]), Capture(frames=[])
        sample = adaptive_frames(fake_cv(first, second), 'mock.mp4', 3)
        self.assertEqual((len(sample), sample.requested_frames), (0, 3))
        self.assertTrue(first.released and second.released)
        closed = Capture(opened=False)
        self.assertFalse(list(adaptive_frames(fake_cv(closed), 'mock.mp4', 3)))
        self.assertTrue(closed.released)

    def test_metric_error_releases_capture(self):
        capture = Capture()
        cv = fake_cv(capture)
        cv.Laplacian = Mock(side_effect=RuntimeError('metric error'))
        with self.assertRaisesRegex(RuntimeError, 'metric error'):
            adaptive_frames(cv, 'mock.mp4', 3)
        self.assertTrue(capture.released)


if __name__ == '__main__':
    unittest.main()
