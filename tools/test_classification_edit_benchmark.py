"""Synthetic desktop edit latency. Run python -B -m tools.test_classification_edit_benchmark."""

import unittest
from contextlib import closing
from itertools import zip_longest
from pathlib import Path
from statistics import median
from tempfile import TemporaryDirectory
from time import perf_counter_ns

from tools.test_classification_sqlite import SCHEMA, connect


def identity(i):
    name = f'clip-{i}.mp4'
    return f'test:{i}', name, f'/synthetic/dir/{name}', 100, i


def synthetic(count):
    """Same ordered rows as ClassificationScaleBenchmark.synthetic(count), including empty overrides."""
    ids = range(1, count + 1)
    yield 'identity', 'i', ((i, *identity(i)) for i in ids)
    yield 'imported', 'pos', ((i, f'test:{i}', i - 1) for i in ids)
    yield 'label', 'i,pos', ((i, label, pos) for i in ids for pos, label in enumerate(('HD', 'TRAVEL')))
    yield 'reported_group', 'i,pos', (
        (i, '00000000-0000-0000-0000-000000000001', 'face-group-0001', 0) for i in ids if i % 4 == 0)
    yield 'tag', 'i,pos', ()
    yield 'excluded', 'mapPos,pos', ((i, 'HD', i // 10 - 1, 0) for i in ids if i % 10 == 0)
    yield 'person_override', 'pos', ((i, i // 20 - 1) for i in ids if i % 20 == 0)
    yield 'override_group', 'i,pos', ()
    choices = [('sky', 'Sky', 'Blue', 'blue'), ('lake', 'Lake', 'Water', 'water'), ('fog', 'Fog', None, None)]
    yield 'decision', 'mapPos,pos', (
        (i, *choice, i // 5 - 1, pos) for i in ids if i % 5 == 0 for pos, choice in enumerate(choices))


def patch(db, key, exclude):
    """PrototypeStore.patch for one existing imported identity, replacing only its exclusion set."""
    with db:
        db.execute('BEGIN EXCLUSIVE')
        if db.execute('SELECT count(*) FROM meta').fetchone() != (1,):
            raise ValueError('Expected initialized candidate')
        i, = db.execute('SELECT i FROM identity WHERE mediaKey=? AND name=? AND path=? AND size=? AND dateModified=?',
                        key).fetchone()
        previous = db.execute('SELECT mapPos FROM excluded WHERE i=? LIMIT 1', (i,)).fetchone()
        if previous is None:
            pos = db.execute('SELECT coalesce(max(mapPos),-1) FROM excluded').fetchone()[0] + 1
        else:
            pos, = previous
            db.execute('DELETE FROM excluded WHERE i=?', (i,))
        if exclude:
            db.execute("INSERT INTO excluded VALUES(?,'HD',?,0)", (i, pos))
        else:
            db.execute('''DELETE FROM identity WHERE i=?
                AND NOT EXISTS (SELECT 1 FROM imported WHERE imported.i=identity.i)
                AND NOT EXISTS (SELECT 1 FROM excluded WHERE excluded.i=identity.i)
                AND NOT EXISTS (SELECT 1 FROM person_override WHERE person_override.i=identity.i)
                AND NOT EXISTS (SELECT 1 FROM decision WHERE decision.i=identity.i)''', (i,))
        db.execute('UPDATE meta SET generation=generation+1')


class ClassificationEditBenchmark(unittest.TestCase):
    def test_single_edit(self):
        for count in ((10_000, 50_000) if __name__ == '__main__' else (100,)):
            with self.subTest(count=count), TemporaryDirectory() as tmp:
                path = Path(tmp) / 'edit.candidate.db'
                with closing(connect(path)) as db:
                    db.execute('PRAGMA synchronous=FULL')
                    self.assertEqual(db.execute('PRAGMA synchronous').fetchone(), (2,))
                    self.assertEqual(db.execute('PRAGMA journal_mode').fetchone(), ('delete',))
                    self.assertEqual(db.execute('PRAGMA foreign_keys').fetchone(), (1,))
                    db.executescript(SCHEMA.read_text(encoding='utf-8'))
                    with db:
                        db.execute('INSERT INTO meta(singleton,baseline,generation) VALUES(1,1,1)')
                        for table, _, rows in synthetic(count):
                            columns = db.execute(f'PRAGMA table_info({table})').fetchall()
                            db.executemany(f'INSERT INTO {table} VALUES({",".join("?" for _ in columns)})', rows)
                    key = identity(1)
                    samples = []
                    for step in range(24):
                        exclude = step % 2 == 0
                        start = perf_counter_ns()
                        patch(db, key, exclude)
                        elapsed = perf_counter_ns() - start
                        if step >= 4:
                            samples.append(elapsed / 1e6)
                        self.assertEqual(db.execute('SELECT generation FROM meta').fetchone(), (step + 2,))
                        self.assertEqual(db.execute('SELECT id,mapPos,pos FROM excluded WHERE i=1').fetchall(),
                                         [('HD', count // 10, 0)] if exclude else [])
                with closing(connect(path)) as db:
                    self.assertEqual(db.execute('PRAGMA integrity_check').fetchall(), [('ok',)])
                    self.assertEqual(db.execute('PRAGMA foreign_key_check').fetchall(), [])
                    self.assertEqual(db.execute('SELECT baseline,generation FROM meta').fetchall(), [(1, 25)])
                    for table, order, rows in synthetic(count):
                        stored = db.execute(f'SELECT * FROM {table} ORDER BY {order}')
                        for expected, actual in zip_longest(rows, stored):
                            if expected != actual:
                                self.fail(f'Unexpected {table} contents after reopen')
                if __name__ == '__main__':
                    print(f'SQLite rows={count} bytes={path.stat().st_size} '
                          f'editMedianMs={median(samples):.3f} editP95Ms={sorted(samples)[18]:.3f}', flush=True)


if __name__ == '__main__':
    unittest.main()
