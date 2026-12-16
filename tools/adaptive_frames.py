"""Bounded sampling for local BGR video analysis. No OpenCV import at module load."""
from dataclasses import dataclass
from math import isfinite

if __package__:
    from .visual_video_tags import bounded_frame
else:
    from visual_video_tags import bounded_frame


@dataclass(frozen=True)
class FrameSample:
    # This is the planned count, not the count of successful/usable probes.
    requested_frames: int
    frames: tuple

    def __iter__(self):
        return iter(self.frames)

    def __len__(self):
        return len(self.frames)


def _target(total, fps, limit):
    if not total:
        return limit
    count = min(limit, total)
    if isfinite(fps) and fps > 0:
        seconds = total / fps
        count = min(count, 1 + sum(seconds >= threshold for threshold in (3, 12, 60, 300)))
    return count


def _score(cv, frame, signatures):
    # Keep the BGR source intact for downstream vision/face analysis. Only score a small proxy.
    height, width = frame.shape[:2]
    edge = max(width, height)
    if edge > 256:
        frame = cv.resize(frame, (max(1, width * 256 // edge), max(1, height * 256 // edge)),
                          interpolation=cv.INTER_AREA)
    gray = cv.cvtColor(frame, cv.COLOR_BGR2GRAY)
    # Conservative heuristics, not confidence scores. Avoid rejecting all dark night scenes.
    if gray.mean() < 6 or gray.std() < 3:
        return None
    sharpness = cv.Laplacian(gray, cv.CV_32F).var()
    if sharpness < 12:
        return None
    signature = cv.resize(frame, (16, 16), interpolation=cv.INTER_AREA)
    if any(cv.norm(signature, prior, cv.NORM_L1) < 6 * signature.size for prior in signatures):
        return None
    return sharpness, signature


def _sample(cv, capture, total, target):
    # One winner per time segment, up to three probes each, regardless of video length.
    probes = min(total, 3 * target) if total else 3 * target
    seek = total > probes
    frames, signatures = [], []
    decoded = False
    for segment in range(target):
        start, stop = segment * probes // target, (segment + 1) * probes // target
        best_score = -1
        winner = signature = None
        for probe in range(start, stop):
            if seek:
                position = (2 * probe + 1) * total // (2 * probes)
                if not capture.set(cv.CAP_PROP_POS_FRAMES, position):
                    if not decoded:
                        return (), False
                    continue
            ok, frame = capture.read()
            if not ok or frame is None or not frame.size:
                if not seek:
                    if winner is not None:
                        frames.append(winner)
                    return tuple(frames), decoded
                continue
            decoded = True
            quality = _score(cv, frame, signatures)
            if quality is not None:
                sharpness, candidate = quality
                # Prefer segment centers at comparable quality; don't let noise dominate.
                score = min(sharpness, 500) * (1.15 if probe == (start + stop) // 2 else 1)
                if score > best_score:
                    best_score, signature = score, candidate
                    winner = bounded_frame(cv, frame)
            del frame
        if winner is not None:
            frames.append(winner)
            signatures.append(signature)
    return tuple(frames), decoded


def adaptive_frames(cv2, path, max_frames):
    """Return an iterable of at most five BGR frames, each at most 960 px on its long edge.

    Use sample.requested_frames for requestedFrames. Target 1/2/3/4/5 frames at
    0/3/12/60/300 seconds, capped by max_frames and known frame count. A complete
    short clip can therefore be ANALYZED below the cap. Never lower the target to
    hide decoding failures or quality rejections. Unknown length uses a bounded prefix.
    """
    if type(max_frames) is not int or not 1 <= max_frames <= 5:
        raise ValueError('max_frames must be an integer from 1 to 5')
    capture = cv2.VideoCapture(str(path))
    try:
        if not capture.isOpened():
            return FrameSample(max_frames, ())
        count = capture.get(cv2.CAP_PROP_FRAME_COUNT)
        total = int(count) if isfinite(count) and count >= 1 else 0
        target = _target(total, capture.get(cv2.CAP_PROP_FPS), max_frames)
        frames, decoded = _sample(cv2, capture, total, target)
    finally:
        capture.release()
    if not decoded and total > 3 * target:
        # A failed seek may leave the decoder at EOF. Reopen once, never scan to the end.
        capture = cv2.VideoCapture(str(path))
        try:
            if capture.isOpened():
                frames, _ = _sample(cv2, capture, 0, target)
        finally:
            capture.release()
    return FrameSample(target, frames)
