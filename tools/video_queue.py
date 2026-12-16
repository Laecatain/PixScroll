"""Single-video checkpoints for the desktop visual pipeline (no person grouping)."""
from collections import Counter
from contextlib import closing
from copy import deepcopy
from hashlib import sha256
import json
from pathlib import Path
import sqlite3
import sys

if __package__:
    from .analyze_video_visuals import CLASSIFIER_VERSION, cached_analysis, desktop_digest
else:
    from analyze_video_visuals import CLASSIFIER_VERSION, cached_analysis, desktop_digest


_APP_ID = 0x50535651  # PSVQ
_SCHEMA = ('CREATE TABLE video_queue (key TEXT PRIMARY KEY, state TEXT NOT NULL, '
           'analysis TEXT) WITHOUT ROWID')


def _prepare(db, new):
    with db:
        db.execute('BEGIN IMMEDIATE')
        app_id = db.execute('PRAGMA application_id').fetchone()[0]
        version = db.execute('PRAGMA user_version').fetchone()[0]
        schema = db.execute('SELECT sql FROM sqlite_master').fetchall()
        if new and not schema and not app_id and not version:
            db.execute(_SCHEMA)
            db.execute(f'PRAGMA application_id = {_APP_ID}')
            db.execute('PRAGMA user_version = 1')
        elif (app_id, version, schema) != (_APP_ID, 1, [(_SCHEMA,)]):
            raise ValueError('Expected a dedicated PixScroll video queue v1 database')


def _save(db, key, state, visual=None):
    # Each transition commits independently; never hold a lock across inference.
    payload = json.dumps(visual) if visual is not None else None
    with db:
        db.execute('INSERT OR REPLACE INTO video_queue VALUES (?, ?, ?)', (key, state, payload))


def _complete(value, config):
    if config.get('sampling') == 'adaptive-v1':
        return cached_analysis(value, config['frames'], adaptive=True)
    return cached_analysis(value, config['frames'])


def _lookup(db, key, config):
    row = db.execute("SELECT analysis FROM video_queue WHERE key=? AND state='done' "
                     "AND length(CAST(analysis AS BLOB)) <= 65536", (key,)).fetchone()
    if row:
        try:
            return _complete(json.loads(row[0]), config)
        except (ValueError, TypeError, RecursionError):
            pass  # Unreadable payload: reanalyze instead of trusting the checkpoint.
    return None


def _fresh(path, base, config, run_pending):
    row, = run_pending([(path, deepcopy(base))])
    if any(row.get(k) != base.get(k) for k in ('mediaKey', 'path')):
        raise ValueError('Unexpected result identity')
    value = row['visualAnalysis']
    if value.get('status') == 'NO_FRAMES':
        return 'empty', None
    if value.get('status') == 'LIMITED_SAMPLE':
        # Validate counts and rebuild tags against the actual decoded frame count.
        count = value.get('sampledFrames')
        requested = value.get('requestedFrames')
        if (type(count) is int and type(requested) is int and 0 < count < requested <= config['frames']
                and (requested == config['frames'] or config.get('sampling') == 'adaptive-v1')):
            partial = cached_analysis(dict(value, status='ANALYZED', requestedFrames=count), count)
            if partial is not None:
                return 'partial', dict(partial, status='LIMITED_SAMPLE', requestedFrames=requested)
        raise ValueError('Invalid partial analysis')
    visual = _complete(value, config)
    if visual is None:
        raise ValueError('Invalid visual analysis')
    return 'done', visual


def _one(db, path, base, config, run_pending):
    try:
        digest = desktop_digest(path)
    except OSError:
        return 'failed', None
    if base.get('_expectedDesktopSha256') not in (None, digest):
        return 'failed', None
    # Include the entire current rule result, not just content or a file name.
    metadata = {k: v for k, v in base.items() if k != '_expectedDesktopSha256'}
    identity = json.dumps([digest, CLASSIFIER_VERSION, config, metadata], sort_keys=True, allow_nan=False)
    key = sha256(identity.encode()).hexdigest()
    visual = _lookup(db, key, config)
    state = 'reused'
    if visual is None:
        _save(db, key, 'running')
    try:
        if visual is None:
            state, visual = _fresh(path, metadata, config, run_pending)
        if desktop_digest(path) != digest:
            state, visual = 'failed', None
    except Exception:
        # Never persist model errors, file names or other exception details.
        # Interrupts propagate and leave a retryable running record.
        state, visual = 'failed', None
    if state != 'reused':
        _save(db, key, state, visual if state == 'done' else None)
    if visual is None:
        return state, None
    return state, dict(metadata, visualAnalysis=visual, desktopSha256=digest)


def run_queue(work, config, run_pending, db_path, *, on_state=None):
    """Return ordered usable rows (possibly []); partial samples are retried.

    Invalid config/foreign schema raises ValueError; database failures raise
    RuntimeError or OSError. Per-item errors are counted, not propagated.
    """
    if not isinstance(config, dict) or not isinstance(config.get('digest'), str) or not config['digest'].strip():
        raise ValueError('Queue requires an installed model digest')
    if type(config.get('frames')) is not int or not 1 <= config['frames'] <= 5:
        raise ValueError('Queue requires 1 to 5 requested frames')
    path = Path(db_path)
    if path.suffix.lower() not in {'.db', '.sqlite', '.sqlite3'} or path.is_symlink() or ':' in path.name:
        raise ValueError('Use a dedicated .db, .sqlite or .sqlite3 queue file')
    if not path.exists():
        for suffix in ('-journal', '-wal', '-shm'):
            sidecar = path.with_name(path.name + suffix)
            if sidecar.exists() or sidecar.is_symlink():
                raise ValueError('Choose a queue path without existing SQLite sidecars')
    try:
        path.touch(exist_ok=False)
        new = True
    except FileExistsError:
        new = False
        # Check ownership before SQLite can create sidecars or recover a foreign journal.
        if not path.is_file():
            raise ValueError('Expected a regular queue file')
        with path.open('rb') as stream:
            header = stream.read(72)
        if not header.startswith(b'SQLite format 3\0') or header[68:72] != _APP_ID.to_bytes(4, 'big'):
            raise ValueError('Expected a dedicated PixScroll video queue database')
    results, counts = [], Counter()
    try:
        with closing(sqlite3.connect(path)) as db:
            _prepare(db, new)
            for index, (video, base) in enumerate(work, 1):
                state, row = _one(db, video, base, config, run_pending)
                if row is not None:
                    results.append(row)
                if on_state is not None:
                    on_state(state)
                counts[state] += 1
                print(f"Queue {index}/{len(work)}: {state}; reused={counts['reused']} "
                      f"done={counts['done']} partial={counts['partial']} "
                      f"empty={counts['empty']} failed={counts['failed']}", file=sys.stderr, flush=True)
    except sqlite3.Error:
        raise RuntimeError('Could not open or update the video queue database') from None
    return results
