"""Offline, report-local face grouping. Keep embeddings in memory, not in reports.

Use a recent OpenCV Python build with FaceDetectorYN and FaceRecognizerSF for
extraction, and pass the paths to existing YuNet and SFace ONNX files. This module
never fetches models, identifies people by name, or writes frames or embeddings.
"""
from __future__ import annotations

from collections.abc import Hashable, Iterable, Mapping
from math import fsum, isfinite, sqrt
from os import PathLike, fspath
from pathlib import Path
from typing import Any, TypeVar

__all__ = ["FaceExtractor", "group_faces"]

_VideoKey = TypeVar("_VideoKey", bound=Hashable)
_Vector = tuple[float, ...]
# Intentionally stricter than the tutorial's 0.363 SFace LFW verification cutoff.
# This is a heuristic favoring missed links over false ones, not a calibrated rate.
_MIN_COSINE = 0.60
_MIN_FACE_SIDE = 32


def _model_file(path: str | PathLike[str], label: str) -> str:
    raw = fspath(path)
    if "://" in raw or raw.replace("\\", "/").startswith("//"):
        raise ValueError(f"{label} must be an explicit local ONNX file path")
    model = Path(raw)
    if not model.is_file():
        raise FileNotFoundError(f"{label} ONNX file not found; supply an existing local file")
    return str(model)


def _unit_vector(values: Iterable[float]) -> _Vector | None:
    if isinstance(values, (str, bytes, bytearray)):
        return None
    try:
        vector = tuple(float(value) for value in values)
    except (TypeError, ValueError, OverflowError):
        return None
    if not vector or not all(isfinite(value) for value in vector):
        return None
    scale = max(map(abs, vector))
    if scale == 0:
        return None
    scaled = tuple(value / scale for value in vector)
    norm = sqrt(fsum(value * value for value in scaled))
    return tuple(value / norm for value in scaled)


class FaceExtractor:
    """Load one YuNet detector and one SFace recognizer from local ONNX files.

    Instances are for serial use: detection changes the input size per frame.
    OpenCV is imported here, not when importing this module or grouping vectors.
    """

    def __init__(self, detector_path: str | PathLike[str], recognizer_path: str | PathLike[str]):
        detector = _model_file(detector_path, "YuNet detector")
        recognizer = _model_file(recognizer_path, "SFace recognizer")
        try:
            import cv2
        except ImportError as exc:
            raise RuntimeError("Face extraction requires a working OpenCV Python installation") from exc
        try:
            create_detector = cv2.FaceDetectorYN.create
            create_recognizer = cv2.FaceRecognizerSF.create
        except AttributeError as exc:
            raise RuntimeError("OpenCV must provide FaceDetectorYN and FaceRecognizerSF") from exc
        try:
            self._detector = create_detector(detector, "", (320, 320), 0.9)
        except cv2.error as exc:
            raise RuntimeError("OpenCV could not load the local YuNet detector model") from exc
        try:
            self._recognizer = create_recognizer(recognizer, "")
        except cv2.error as exc:
            raise RuntimeError("OpenCV could not load the local SFace recognizer model") from exc

    def extract(self, frame: Any) -> list[_Vector]:
        """Return one in-memory, L2-normalized vector per accepted face.

        Pass a BGR uint8 frame (e.g. from OpenCV VideoCapture). None, empty BGR
        frames and frames without accepted faces return an empty list.
        """
        if frame is None:
            return []
        shape = getattr(frame, "shape", ())
        if len(shape) != 3 or shape[2] != 3 or str(getattr(frame, "dtype", "")) != "uint8":
            raise ValueError("Expected an OpenCV BGR uint8 frame with shape (height, width, 3)")
        height, width = shape[:2]
        if min(width, height) < _MIN_FACE_SIDE:
            return []
        self._detector.setInputSize((width, height))
        _, faces = self._detector.detect(frame)
        if faces is None:
            return []
        vectors = []
        eligible = (face for face in faces if all(map(isfinite, face)) and min(face[2], face[3]) >= _MIN_FACE_SIDE)
        for face in sorted(eligible, key=lambda face: float(face[2]) * float(face[3]), reverse=True)[:4]:
            aligned = self._recognizer.alignCrop(frame, face)
            feature = self._recognizer.feature(aligned)
            vector = _unit_vector(feature.reshape(-1))
            if vector is not None:
                vectors.append(vector)
        return vectors


def group_faces(vectors_by_video: Mapping[_VideoKey, Iterable[Iterable[float]]]) -> dict[_VideoKey, list[str]]:
    """Return original video keys mapped to unique, report-local group IDs.

    Process videos and vectors in input order. Accept a vector into an existing
    cluster only if it clears the cosine floor with every member of exactly one
    cluster. This prevents transitive chains; ambiguous vectors are left out. Skip
    invalid vectors and never compare different dimensions. Emit a cluster only
    when at least two distinct videos contributed to it. IDs are sequential, not
    derived from embeddings, and are not stable across changed inputs or order.

    This is a dependency-free, in-memory comparison of sampled faces, not an
    identity decision. For large libraries, bound the number of sampled vectors
    as the number of comparisons can grow quadratically.
    """
    result: dict[_VideoKey, list[str]] = {key: [] for key in vectors_by_video}
    clusters_by_size: dict[int, list[tuple[set[_Vector], set[_VideoKey]]]] = {}
    clusters: list[tuple[set[_Vector], set[_VideoKey]]] = []
    for video, vectors in vectors_by_video.items():
        seen: set[_Vector] = set()
        for values in vectors:
            vector = _unit_vector(values)
            if vector is None or vector in seen:
                continue
            seen.add(vector)
            candidates = clusters_by_size.setdefault(len(vector), [])
            match = None
            for members, videos in candidates:
                if not all(fsum(a * b for a, b in zip(vector, member)) >= _MIN_COSINE
                           for member in members):
                    continue
                if match is not None:
                    break  # Multiple eligible clusters: do not choose or merge them.
                match = (members, videos)
            else:
                if match is None:
                    cluster = ({vector}, {video})
                    candidates.append(cluster)
                    clusters.append(cluster)
                else:
                    members, videos = match
                    members.add(vector)
                    videos.add(video)

    group_number = 0
    for _, videos in clusters:
        if len(videos) < 2:
            continue
        group_number += 1
        group_id = f"face-group-{group_number:04d}"
        for video in videos:
            result[video].append(group_id)
    return result
