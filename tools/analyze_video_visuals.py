"""Desktop-only visual classification for a small, explicitly selected video batch."""
import argparse
from collections import Counter
import json
from hashlib import file_digest
from pathlib import Path
from uuid import uuid4

if __package__:
    from .adaptive_frames import adaptive_frames
    from .classify_video_manifest import CLASSIFIER_VERSION, classify
    from .video_manifest_io import MAX_JSON_BYTES, digest_field, read_json, validate_rows
    from .visual_video_tags import LocalVisualTagger, CORE_TAGS as TAGS, open_name, sample_frames
else:
    from adaptive_frames import adaptive_frames
    from classify_video_manifest import CLASSIFIER_VERSION, classify
    from video_manifest_io import MAX_JSON_BYTES, digest_field, read_json, validate_rows
    from visual_video_tags import LocalVisualTagger, CORE_TAGS as TAGS, open_name, sample_frames

# v2 could cache all-invalid model responses as successful empty votes.
VISUAL_PIPELINE_VERSION = 3
VIDEO_SUFFIXES = {".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v", ".3gp", ".flv", ".wmv", ".mpg", ".mpeg"}


def plan(videos, root, *, defer_digest=False, claimed_files=None):
    validate_rows(videos, "videos", limit=50)
    work, seen = [], set()
    seen_files = set() if claimed_files is None else claimed_files
    for index, video in enumerate(videos):
        try:
            result = classify(video)
            if video.get("path") is not None and video.get("folderPath") is not None and video["path"] != video["folderPath"]:
                raise ValueError("path and folderPath disagree")
            alias = video.get("desktopFile")
            if not isinstance(alias, str) or not alias.strip():
                raise ValueError("desktopFile must be a non-empty relative video path")
            path = Path(alias)
            if path.anchor or ":" in alias or ".." in path.parts:
                raise ValueError("desktopFile must be relative to the selected video directory")
            path = (root / path).resolve()
            if not path.is_relative_to(root) or path.suffix.lower() not in VIDEO_SUFFIXES or not path.is_file():
                raise ValueError("desktopFile must resolve to an existing local video inside the selected directory")
            key = result["mediaKey"] or result["path"]
            if not key or key in seen:
                raise ValueError("each row needs a unique media key or original path")
            seen.add(key)
            stat = path.stat()
            file_key = (stat.st_dev, stat.st_ino) if stat.st_ino else path
            if file_key in seen_files:
                raise ValueError("a desktop video cannot be assigned to multiple rows")
            seen_files.add(file_key)
            if result["size"] and stat.st_size != result["size"]:
                raise ValueError("desktop copy size differs from the manifest")
            phone = digest_field(video, 'sha256')
            bound = digest_field(video, 'desktopSha256')
            if phone and bound and phone != bound:
                raise ValueError('conflicting phone and desktop SHA-256')
            if phone:
                result['phoneSha256'] = phone
            expected = phone or bound
            if expected:
                if not defer_digest and desktop_digest(path) != expected:
                    raise ValueError('desktop copy differs from the manifest SHA-256')
                result['_expectedDesktopSha256'] = expected
            work.append((path, result))
        except (ValueError, OSError, RuntimeError) as exc:
            raise ValueError(f"videos[{index}]: {exc}") from exc
    return work


def analyze(work, frames_for, tagger, face_extractor=None, grouper=None, *, requested_frames=3,
            caller_checks_digest=False):
    if (face_extractor is None) != (grouper is None):
        raise ValueError("face extractor and grouper must be supplied together")
    observations = {}
    results = []
    for index, (path, result) in enumerate(work):
        # Queue and incremental wrappers verify each file around this callback.
        expected = result.get('_expectedDesktopSha256') or result.get('phoneSha256')
        digest = None if caller_checks_digest else desktop_digest(path)
        if digest is not None and expected and digest != expected:
            raise ValueError('desktop copy differs from the manifest SHA-256')
        votes, open_votes, open_names, decoded = Counter(), Counter(), {}, 0
        vectors = []
        frames = frames_for(path)
        target = getattr(frames, 'requested_frames', requested_frames)
        for frame in frames:
            decoded += 1
            fixed, proposed = tagger.tags(frame)
            votes.update(fixed)
            for name in proposed:
                key = name.lower()
                open_names.setdefault(key, name)
                open_votes[key] += 1
            if face_extractor is not None:
                vectors.extend(face_extractor.extract(frame)[:4])
        if digest is not None and desktop_digest(path) != digest:
            raise ValueError('desktop copy changed during analysis')
        results.append({**{key: value for key, value in result.items() if key != '_expectedDesktopSha256'}, "visualAnalysis": {
            "status": ("NO_FRAMES" if not decoded else
                       "LIMITED_SAMPLE" if decoded < target else "ANALYZED"),
            "sampledFrames": decoded, "requestedFrames": target,
            "tags": [{"id": tag, "displayName": TAGS[tag], "supportFrames": votes[tag],
                      "status": "SUGGESTED" if votes[tag] >= 2 else "REVIEW"} for tag in sorted(votes)],
            'openTags': [{'name': open_names[key], 'supportFrames': open_votes[key]}
                         for key in sorted(open_votes, key=lambda key: (-open_votes[key], key))[:8]],
        }})
        if digest is not None:
            results[-1]['desktopSha256'] = digest
        if face_extractor is not None:
            observations[str(index)] = vectors
    if grouper is not None:
        groups = grouper(observations)
        for index, result in enumerate(results):
            result["personGroupCandidates"] = groups.get(str(index), [])
    return results


def desktop_digest(path):
    with path.open('rb') as stream:
        return file_digest(stream, 'sha256').hexdigest()


def cached_analysis(value, frames, *, adaptive=False):
    if not isinstance(value, dict) or value.get('status') != 'ANALYZED':
        return None
    if adaptive:
        target = value.get('requestedFrames')
        if type(target) is not int or not 1 <= target <= frames:
            return None
        frames = target
    for field in ('sampledFrames', 'requestedFrames'):
        if type(value.get(field)) is not int or value[field] != frames:
            return None
    tags = value.get('tags')
    if not isinstance(tags, list) or len(tags) > len(TAGS):
        return None
    safe = {}
    for tag in tags:
        if not isinstance(tag, dict) or not isinstance(tag.get('id'), str):
            return None
        key, count = tag['id'], tag.get('supportFrames')
        if key not in TAGS or key in safe or type(count) is not int or not 1 <= count <= frames:
            return None
        safe[key] = {'id': key, 'displayName': TAGS[key], 'supportFrames': count,
                     'status': 'SUGGESTED' if count >= 2 else 'REVIEW'}
    # Only an explicit empty list confirms the absence of open candidates.
    candidates = value.get('openTags')
    if not isinstance(candidates, list) or len(candidates) > 8:
        return None
    names = {}
    for tag in candidates:
        name = open_name(tag.get('name')) if isinstance(tag, dict) else None
        count = tag.get('supportFrames') if name else None
        if not name or name.lower() in names or type(count) is not int or not 1 <= count <= frames:
            return None
        names[name.lower()] = {'name': name, 'supportFrames': count}
    return {'status': 'ANALYZED', 'sampledFrames': frames, 'requestedFrames': frames,
            'tags': [safe[key] for key in sorted(safe)],
            'openTags': sorted(names.values(), key=lambda tag: (-tag['supportFrames'], tag['name'].lower()))}


def incremental(work, previous, config, analyze_pending):
    old = {}
    if (previous is not None and previous.get('incrementalConfig') == config
            and previous.get('visualPipelineVersion') == config.get('pipeline')):
        previous_rows = previous.get('results')
        validate_rows(previous_rows, 'previous results', limit=50)
        for row in previous_rows:
            if not isinstance(row, dict):
                raise ValueError('Expected an object in previous results')
            key = (row.get('mediaKey'), row.get('path'))
            if any(value is not None and not isinstance(value, str) for value in key):
                raise ValueError('Invalid identity in previous results')
            old[key] = row if key not in old else None
    output = []
    for path, base in work:
        digest = desktop_digest(path)
        if base.get('_expectedDesktopSha256') not in (None, digest):
            raise ValueError('desktop copy differs from the manifest SHA-256')
        cached = old.get((base.get('mediaKey'), base.get('path')))
        visual = None
        if cached and cached.get('desktopSha256') == digest:
            visual = cached_analysis(cached.get('visualAnalysis'), config['frames'],
                                     adaptive=config.get('sampling') == 'adaptive-v1')
        if visual is not None:
            result = {**base, 'visualAnalysis': visual}
        else:
            result, = analyze_pending([(path, base)])
        if desktop_digest(path) != digest:
            raise ValueError('A desktop video changed during analysis; retry with a stable copy')
        output.append({**{key: value for key, value in result.items() if key != '_expectedDesktopSha256'},
                       'desktopSha256': digest})
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("video_root", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--model", required=True, help="Exact installed local Ollama vision model name")
    parser.add_argument("--frames", type=int, choices=range(1, 6), default=3)
    parser.add_argument("--port", type=int, default=11434)
    parser.add_argument("--face-detector", type=Path, help="Opt in with a local YuNet ONNX file")
    parser.add_argument("--face-recognizer", type=Path, help="Opt in with a local SFace ONNX file")
    parser.add_argument("--previous", type=Path, help="Reuse completed visual tags from a trusted previous report")
    parser.add_argument("--adaptive", action="store_true", help="Choose up to --frames representative frames by duration and quality")
    parser.add_argument("--queue", type=Path, help="Resume one video at a time in a dedicated local SQLite database")
    args = parser.parse_args()
    if args.queue and args.previous:
        parser.error("--queue and --previous are mutually exclusive")
    if (args.previous or args.queue) and (args.face_detector or args.face_recognizer):
        parser.error("incremental reuse does not support person grouping; run a distinct report for grouping")
    if bool(args.face_detector) != bool(args.face_recognizer):
        parser.error("supply both face model files or neither")
    if not 1 <= args.port <= 65535:
        parser.error("port must be between 1 and 65535")
    try:
        if args.queue:
            reserved = {Path(str(args.queue.resolve()) + suffix) for suffix in ('', '-journal', '-wal', '-shm')}
            if args.output.resolve() in reserved or args.manifest.resolve() in reserved:
                raise ValueError("queue must be separate from the output and manifest")
        if args.output.exists():
            raise ValueError("output already exists")
        root = args.video_root.resolve(strict=True)
        if not root.is_dir():
            raise ValueError("video_root must be a directory")
        data = read_json(args.manifest)
        # Each execution path validates content immediately around its own analysis.
        work = plan(data.get("videos") if isinstance(data, dict) else data, root, defer_digest=True)
        import cv2
        tagger = LocalVisualTagger(cv2, args.model, args.port)
        extractor = grouper = None
        if args.face_detector:
            if __package__:
                from .visual_face_groups import FaceExtractor, group_faces
            else:
                from visual_face_groups import FaceExtractor, group_faces
            extractor, grouper = FaceExtractor(args.face_detector, args.face_recognizer), group_faces
        try:
            sampler = adaptive_frames if args.adaptive else sample_frames

            def run_pending(items):
                return analyze(items, lambda path: sampler(cv2, path, args.frames), tagger, extractor, grouper,
                               requested_frames=args.frames, caller_checks_digest=bool(args.queue or args.previous))

            config = None
            if extractor is None and isinstance(tagger.digest, str) and tagger.digest:
                config = {'model': args.model, 'digest': tagger.digest, 'frames': args.frames,
                          'pipeline': VISUAL_PIPELINE_VERSION}
                if args.adaptive:
                    config['sampling'] = 'adaptive-v1'
            if (args.previous or args.queue) and config is None:
                raise ValueError('Incremental reuse requires a local model with an installed digest')
            previous = read_json(args.previous) if args.previous else None
            if args.previous and (not isinstance(previous, dict) or previous.get('schemaVersion') != 1):
                raise ValueError('Expected a schema v1 previous report')
            if args.queue:
                if __package__:
                    from .video_queue import run_queue
                else:
                    from video_queue import run_queue
                results = run_queue(work, config, run_pending, args.queue)
                if not results:
                    raise ValueError('Queue produced no usable results; retry with the same queue')
            else:
                results = incremental(work, previous, config, run_pending) if previous is not None else run_pending(work)
        except cv2.error as exc:
            raise ValueError("OpenCV could not decode or analyze a sampled frame") from exc
        report = {"schemaVersion": 1, "classifierVersion": CLASSIFIER_VERSION,
                  "visualModel": args.model, "visualPipelineVersion": VISUAL_PIPELINE_VERSION, "results": results}
        if config is not None:
            report['incrementalConfig'] = config
        if extractor is not None:
            report["personGrouping"] = {"scope": uuid4().hex, "status": "REVIEW", "method": "yunet-sface-v1"}
        encoded = (json.dumps(report, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
        if len(encoded) > MAX_JSON_BYTES:
            raise ValueError("report exceeds 32 MiB")
        with args.output.open("xb") as stream:
            stream.write(encoded)
    except ImportError as exc:
        parser.exit(2, f"Missing desktop dependency: {exc}\n")
    except (OSError, ValueError, RuntimeError) as exc:
        parser.exit(2, f"Visual analysis failed: {exc}\n")


if __name__ == "__main__":
    main()
