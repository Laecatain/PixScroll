"""Create independent Android classification reports or verify a batch directory."""
import argparse
from collections import Counter
from hashlib import sha256
import json
import os
from pathlib import Path
import sys

from . import analyze_video_visuals as visual
from .classify_video_manifest import CLASSIFIER_VERSION, classify
from .preview_video_classification_import import preview, signature
from .video_manifest_io import (MAX_JSON_BYTES, MAX_JSON_OBJECTS, MAX_VIDEO_ROWS,
                                media_key, parse_json_bytes, read_json, validate_rows)
from .video_queue import run_queue


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':'), allow_nan=False).encode('utf-8')


def objects(value):
    if isinstance(value, dict):
        return 1 + sum(map(objects, value.values()))
    if isinstance(value, list):
        return sum(map(objects, value))
    if isinstance(value, str) and len(value.encode('utf-16-le')) > 2 * 16384:
        raise ValueError('String exceeds Android JSON limit')
    return 0


def check_identities(rows, keys, stamps):
    for i, row in enumerate(rows):
        key = media_key(row) if isinstance(row, dict) else None
        stamp = signature(row) if key else None
        if (not stamp or '\0' in key or max(stamp[1:]) >= 2**63 or
                any(len(s.encode('utf-16-le')) > 2 * limit for s, limit in
                    ((key, 8192), (stamp[0], 8192), (row['name'], 1024)))):
            raise ValueError(f'Invalid Android identity at row {i}')
        if key in keys or stamp in stamps:
            raise ValueError(f'Duplicate media key or path/size/dateModified at row {i}')
        keys.add(key)
        stamps.add(stamp)


def packages(header, rows):
    # Count precisely the bytes written, including the envelope, commas and final LF.
    prefix, suffix = encode(header)[:-1] + b',"results":[', b']}\n'
    overhead = len(prefix) + len(suffix)
    base = objects(header)
    data, count, total = bytearray(prefix), 0, base
    for row in rows:
        raw, cost = encode(row), objects(row)
        if overhead + len(raw) > MAX_JSON_BYTES or base + cost > MAX_JSON_OBJECTS:
            raise ValueError('Single result exceeds report limits')
        if count and (count >= MAX_VIDEO_ROWS or total + cost > MAX_JSON_OBJECTS or
                      len(data) + 1 + len(raw) + len(suffix) > MAX_JSON_BYTES):
            data.extend(suffix)
            yield data
            data, count, total = bytearray(prefix), 0, base
        if count:
            data.extend(b',')
        data.extend(raw)
        count += 1
        total += cost
    if count:
        data.extend(suffix)
        yield data


def visual_rows(args, videos, header, states):
    root = args.video_root.resolve(strict=True)
    if not root.is_dir() or not 1 <= args.port <= 65535:
        raise ValueError('Expected a video directory and port 1..65535')
    claimed = set()
    # Preflight the entire manifest before inference, without retaining all rule labels.
    def plan(start, seen):
        try:
            return visual.plan(videos[start:start + 50], root, defer_digest=True, claimed_files=seen)
        except ValueError as exc:
            raise ValueError(f'Batch starting at {start}: {exc}') from exc

    for start in range(0, len(videos), 50):
        plan(start, claimed)
    import cv2
    tagger = visual.LocalVisualTagger(cv2, args.model, args.port)
    config = dict(model=args.model, digest=tagger.digest, frames=args.frames, pipeline=visual.VISUAL_PIPELINE_VERSION)
    if args.adaptive:
        config['sampling'] = 'adaptive-v1'
    header.update(visualModel=args.model, visualPipelineVersion=visual.VISUAL_PIPELINE_VERSION, incrementalConfig=config)
    sampler = visual.adaptive_frames if args.adaptive else visual.sample_frames

    def pending(items):
        return visual.analyze(items, lambda path: sampler(cv2, path, args.frames), tagger,
                              requested_frames=args.frames, caller_checks_digest=True)

    def results():
        claimed.clear()
        for start in range(0, len(videos), 50):
            print(f'Visual batch {start // 50 + 1}/{(len(videos) + 49) // 50}', file=sys.stderr)
            work = plan(start, claimed)
            yield from run_queue(work, config, pending, args.queue, on_state=states.append)
    return results()


def filename(number):
    return f'part-{number:05d}.json'


def describe(name, data, mode, keys, stamps, partial_flags):
    report = parse_json_bytes(data)
    if not isinstance(report, dict) or 'personGrouping' in report:
        raise ValueError(f'Invalid report: {name}')
    rows = report.get('results')
    validate_rows(rows, 'results')
    check_identities(rows, keys, stamps)
    if not rows or preview(rows, report, require_labels=True)['counts'] != {'MATCHED': len(rows)}:
        raise ValueError(f'Non-importable results: {name}')
    partial = 0
    for row in rows:
        if 'personGroupCandidates' in row or ('visualAnalysis' in row) != (mode == 'visual'):
            raise ValueError(f'Unexpected result type: {name}')
        if mode == 'visual':
            status = row['visualAnalysis'].get('status')
            if status not in ('ANALYZED', 'LIMITED_SAMPLE'):
                raise ValueError(f'Unexpected visual status: {name}')
            partial += status == 'LIMITED_SAMPLE'
        partial_flags.append(row.get('visualAnalysis', {}).get('status') == 'LIMITED_SAMPLE')
    return dict(file=name, bytes=len(data), sha256=sha256(data).hexdigest(), rows=len(rows),
                objects=objects(report), partial=partial)


def index_for(mode, states, parts, partial_flags):
    validate_rows(states, 'states')
    allowed = ('done',) if mode == 'rules' else ('done', 'reused', 'partial', 'empty', 'failed')
    if mode not in ('rules', 'visual') or any(state not in allowed for state in states):
        raise ValueError('Invalid mode or row states')
    counts = Counter(states)
    usable = sum(p['rows'] for p in parts)
    missing = counts['empty'] + counts['failed']
    flags = [s == 'partial' for s in states if s not in ('empty', 'failed')]
    if not usable or usable + missing != len(states) or flags != partial_flags:
        raise ValueError('No usable results or inconsistent row counts')
    return dict(batchVersion=1, mode=mode, inputRows=len(states), resultRows=usable,
                missingRows=missing, counts=counts, states=states, parts=parts,
                statesSha256=sha256(encode(states)).hexdigest())


def create(args):
    out = args.directory
    if args.mode == 'visual':
        queue = args.queue.resolve()
        reserved = {Path(str(queue) + suffix) for suffix in ('', '-journal', '-wal', '-shm')}
        if (args.manifest.resolve() in reserved or out.resolve() in reserved or
                queue.is_relative_to(out.resolve())):
            raise ValueError('Keep the queue separate from input and output')
    manifest = read_json(args.manifest)
    if isinstance(manifest, dict):
        version = manifest.get('schemaVersion', 1)
        if type(version) is not int or version != 1:
            raise ValueError('Expected a v1 manifest')
        manifest = manifest.get('videos')
    validate_rows(manifest, 'videos')
    if not manifest:
        raise ValueError('Empty manifest')
    check_identities(manifest, set(), set())
    out.mkdir()  # Exclusive ownership, including on retries after an interruption.
    header = dict(schemaVersion=1, classifierVersion=CLASSIFIER_VERSION)
    if args.mode == 'rules':
        states = ['done'] * len(manifest)
        rows = map(classify, manifest)
    else:
        states = []
        rows = visual_rows(args, manifest, header, states)
    parts, keys, stamps, partial_flags = [], set(), set(), []
    for number, data in enumerate(packages(header, rows), 1):
        name = filename(number)
        parts.append(describe(name, data, args.mode, keys, stamps, partial_flags))
        with (out / name).open('xb') as stream:
            stream.write(data)
    if len(states) != len(manifest) or keys != {media_key(v) for v, s in zip(manifest, states)
                                               if s not in ('empty', 'failed')}:
        raise ValueError('Unexpected output coverage')
    index = index_for(args.mode, states, parts, partial_flags)
    pending = out / 'index.tmp'
    with pending.open('xb') as stream:
        stream.write(encode(index) + b'\n')
    # Atomic publication without replacing an existing index.
    if os.name == 'nt':
        pending.rename(out / 'index.json')
    else:
        os.link(pending, out / 'index.json')
        pending.unlink()
    return index


def checked_bytes(path):
    if path.is_symlink() or not path.is_file() or path.resolve().parent != path.parent.resolve():
        raise ValueError(f'Missing or unsafe file: {path.name}')
    with path.open('rb') as stream:
        return stream.read(MAX_JSON_BYTES + 1)


def verify(directory):
    index = parse_json_bytes(checked_bytes(directory / 'index.json'))
    if not isinstance(index, dict):
        raise ValueError('Invalid batch index')
    entries = index.get('parts')
    validate_rows(entries, 'parts')
    expected = {'index.json'} | {filename(n) for n in range(1, len(entries) + 1)}
    if {p.name for p in directory.iterdir()} != expected:
        raise ValueError('Missing or unexpected files in batch directory')
    parts, keys, stamps, partial_flags = [], set(), set(), []
    for n, entry in enumerate(entries, 1):
        name = filename(n)  # Never follow paths from an index.
        data = checked_bytes(directory / name)
        if not isinstance(entry, dict) or entry.get('sha256') != sha256(data).hexdigest():
            raise ValueError(f'Digest mismatch: {name}')
        parts.append(describe(name, data, index.get('mode'), keys, stamps, partial_flags))
    actual = index_for(index.get('mode'), index.get('states'), parts, partial_flags)
    if json.dumps(actual, sort_keys=True) != json.dumps(index, sort_keys=True):
        raise ValueError('Batch index metadata mismatch')
    return actual


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='mode', required=True)
    for mode in ('rules', 'visual', 'verify'):
        cmd = commands.add_parser(mode)
        if mode != 'verify':
            cmd.add_argument('manifest', type=Path)
        if mode == 'visual':
            cmd.add_argument('video_root', type=Path)
            cmd.add_argument('--model', required=True)
            cmd.add_argument('--queue', type=Path, required=True)
            cmd.add_argument('--adaptive', action='store_true')
            cmd.add_argument('--frames', type=int, choices=range(1, 6), default=3)
            cmd.add_argument('--port', type=int, default=11434)
        cmd.add_argument('directory', type=Path)
    args = parser.parse_args(argv)
    try:
        index = verify(args.directory) if args.mode == 'verify' else create(args)
    except (ValueError, OSError, RuntimeError, ImportError) as exc:
        parser.exit(2, f'Batch failed: {exc}\n')
    print(f"{args.mode}: parts={len(index['parts'])} results={index['resultRows']}/{index['inputRows']} "
          f"missing={index['missingRows']} states={dict(index['counts'])}")
    return int(bool(index['missingRows'] or index['counts']['partial']))


if __name__ == '__main__':
    sys.exit(main())
