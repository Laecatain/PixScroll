"""Synthetic video queue tests: no decoder, network or model required."""
from contextlib import closing, redirect_stderr
from hashlib import sha256
from io import StringIO
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest

if __package__:
    from .video_queue import run_queue
else:
    from video_queue import run_queue


def analysis(status='ANALYZED', sampled=3, requested=3):
    return dict(status=status, sampledFrames=sampled, requestedFrames=requested,
                tags=[], openTags=[], rawFrame='private-frame', vector=['private-vector'])


class TestVideoQueue(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.db = Path(temp.name) / 'queue.sqlite3'
        self.config = dict(digest='model-summary', model='local', pipeline=2, frames=3)
        self.work = []
        for i in range(4):
            path = self.db.with_name(f'private-video-{i}.mp4')
            path.write_bytes(b'identical')
            self.work.append((path, dict(mediaKey=str(i), path=f'private-path-{i}', classifierVersion='rules-v3')))
        self.calls = []
        self.log = StringIO()
        self.enterContext(redirect_stderr(self.log))

    def process(self, batch):
        (path, base), = batch
        self.calls.append(base['mediaKey'])
        return [dict(base, visualAnalysis=analysis(), personGroupCandidates=['private-person'])]

    def test_resume_interruption_and_reorder(self):
        def interrupt(batch):
            if len(self.calls) == 2:
                raise KeyboardInterrupt
            return self.process(batch)

        digest = sha256(b'identical').hexdigest()
        self.work[0][1]['_expectedDesktopSha256'] = digest
        with self.assertRaises(KeyboardInterrupt):
            run_queue(self.work, self.config, interrupt, self.db)
        rows = run_queue(self.work[::-1], self.config, self.process, self.db)
        self.assertEqual(['0', '1', '3', '2'], self.calls)
        self.assertEqual(['3', '2', '1', '0'], [r['mediaKey'] for r in rows])
        self.assertTrue(all(r['desktopSha256'] == digest and '_expectedDesktopSha256' not in r for r in rows))
        self.assertIn('reused=2', self.log.getvalue())

    def test_empty_partial_and_failed_retried_not_cached(self):
        def mixed(batch):
            row, = self.process(batch)
            if row['mediaKey'] == '0':
                raise RuntimeError('private-error')
            if row['mediaKey'] == '1':
                row['visualAnalysis'] = analysis('NO_FRAMES', 0)
            if row['mediaKey'] == '2':
                row['visualAnalysis'] = analysis('LIMITED_SAMPLE', 1)
            return [row]

        rows = run_queue(self.work, self.config, mixed, self.db)
        self.assertEqual(['2', '3'], [r['mediaKey'] for r in rows])
        self.assertEqual('LIMITED_SAMPLE', rows[0]['visualAnalysis']['status'])
        self.assertIn('done=1 partial=1 empty=1 failed=1', self.log.getvalue())
        self.assertNotIn('private-', self.log.getvalue())
        self.assertNotIn(b'private-', self.db.read_bytes())
        self.assertNotIn('private-', str([r['visualAnalysis'] for r in rows]))
        self.calls.clear()
        self.assertEqual(4, len(run_queue(self.work, self.config, self.process, self.db)))
        self.assertEqual(['0', '1', '2'], self.calls)

    def test_key_covers_content_identity_metadata_and_configuration(self):
        path, base = self.work[0]
        def execute(config, metadata):
            self.assertEqual(1, len(run_queue([(path, metadata)], config, self.process, self.db)))
        execute(self.config, base)
        execute(dict(reversed(list(self.config.items()))), base)
        for change in [dict(path='other'), dict(mediaKey='other'), dict(dateModified=10), dict(classifierVersion='new')]:
            execute(self.config, dict(base, **change))
        for change in [dict(model='other'), dict(digest='other'), dict(pipeline=3)]:
            execute(dict(self.config, **change), base)
        path.write_bytes(b'different')
        execute(self.config, base)
        self.assertEqual(9, len(self.calls))

    def test_reject_changed_missing_mismatched_and_invalid_rows(self):
        self.work[0][0].unlink()
        self.work[1][1]['_expectedDesktopSha256'] = '0' * 64
        def invalid(batch):
            row, = self.process(batch)
            if row['mediaKey'] == '2':
                batch[0][0].write_bytes(b'changed')
            else:
                row['mediaKey'] = 'wrong'
            return [row]
        self.assertEqual([], run_queue(self.work, self.config, invalid, self.db))
        self.assertEqual(['2', '3'], self.calls)
        self.assertEqual([], run_queue(self.work, self.config, lambda _: [], self.db))

    def test_malformed_checkpoint_reanalyzed(self):
        run_queue(self.work[:1], self.config, self.process, self.db)
        with closing(sqlite3.connect(self.db)) as db, db:
            db.execute("UPDATE video_queue SET analysis='{' ")
        run_queue(self.work[:1], self.config, self.process, self.db)
        self.assertEqual(['0', '0'], self.calls)

    def test_missing_open_tags_rebuilt_once_then_explicit_empty_reused(self):
        config = dict(self.config, sampling='adaptive-v1')
        work = self.work[:1]
        initial = run_queue(work, config, self.process, self.db)
        self.assertEqual([], initial[0]['visualAnalysis']['openTags'])
        with closing(sqlite3.connect(self.db)) as db, db:
            cached = json.loads(db.execute('SELECT analysis FROM video_queue').fetchone()[0])
            del cached['openTags']
            db.execute('UPDATE video_queue SET analysis=?', (json.dumps(cached),))
        self.calls.clear()
        self.assertEqual(initial, run_queue(work, config, self.process, self.db))
        self.assertEqual(['0'], self.calls)
        self.assertEqual(initial, run_queue(work, config, self.process, self.db))
        self.assertEqual(['0'], self.calls)

    def test_reject_unowned_files_without_changes(self):
        with self.assertRaises(ValueError):
            run_queue(self.work, {}, self.process, self.db)
        self.assertFalse(self.db.exists())
        sidecar = self.db.with_suffix('.db-journal')
        sidecar.write_bytes(b'private')
        with self.assertRaises(ValueError):
            run_queue(self.work, self.config, self.process, self.db.with_suffix('.db'))
        self.assertEqual(b'private', sidecar.read_bytes())
        for path, data in [(self.db, b''), (self.db.with_suffix('.db'), b'foreign'), (self.work[0][0], b'identical')]:
            path.write_bytes(data)
            with self.assertRaises(ValueError):
                run_queue(self.work, self.config, self.process, path)
            self.assertEqual(data, path.read_bytes())
        foreign = self.db.with_suffix('.sqlite')
        with closing(sqlite3.connect(foreign)) as db:
            db.execute('CREATE TABLE video_queue (key TEXT)')
        before = foreign.read_bytes()
        with self.assertRaises(ValueError):
            run_queue(self.work, self.config, self.process, foreign)
        self.assertEqual(before, foreign.read_bytes())
        self.assertFalse(self.calls)

    def test_adaptive_requested_count(self):
        config = dict(self.config, sampling='adaptive-v1')
        def adaptive(batch):
            row, = self.process(batch)
            row['visualAnalysis'] = (analysis('ANALYZED', 2, 2) if row['mediaKey'] == '0'
                                     else analysis('LIMITED_SAMPLE', 1, 2))
            return [row]
        for _ in range(2):
            rows = run_queue(self.work[:2], config, adaptive, self.db)
            self.assertEqual([2, 2], [r['visualAnalysis']['requestedFrames'] for r in rows])
        self.assertEqual(['0', '1', '1'], self.calls)


if __name__ == '__main__':
    unittest.main()
