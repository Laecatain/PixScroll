"""Offline desktop schema exercise: python -B tools/test_classification_sqlite.py.

Uses only synthetic rows in disposable directories. Timings include Python and host
filesystem overhead; these are not Android measurements or v1 report imports.
"""

import sqlite3
import unittest
from contextlib import closing
from itertools import zip_longest
from pathlib import Path
from tempfile import TemporaryDirectory
from time import perf_counter


SCHEMA = Path(__file__).resolve().parents[1] / 'app/src/debug/resources/classification/prototype.sql'
SCOPE = '00000000-0000-4000-8000-000000000001'
LOCAL = '00000000-0000-4000-8000-000000000002'

# Columns, order to check after reopen, and deterministic per-identity tuples.
# Each tenth override is explicitly empty; decisions include rejection and a merge.
TABLES = {
    'identity': ('i,mediaKey,name,path,size,dateModified', 'i', lambda i: [
        (i, f'test:{i}', f'clip{i}.mp4', f'/synthetic/clip{i}.mp4', 5_000_000_000 + i, 100 + i)]),
    'imported': ('i,mediaKey,pos', 'pos', lambda i: [(i, f'test:{i}', i - 1)]),
    'label': ('i,id,pos', 'i,pos', lambda i: [(i, 'TRAVEL', 0), (i, 'HD', 1)]),
    'reported_group': ('i,scope,localId,pos', 'i,pos', lambda i: [(i, SCOPE, 'face-group-0001', 0)]),
    'tag': ('i,key,name,supportFrames,pos', 'i,pos', lambda i: [(i, 'zed', 'Zed', 256, 0), (i, '山', '山', 1, 1)]),
    'excluded': ('i,id,mapPos,pos', 'mapPos,pos', lambda i: [(i, 'TRAVEL', i - 1, 0)]),
    'person_override': ('i,pos', 'pos', lambda i: [(i, i - 1)]),
    'override_group': ('i,scope,localId,pos', 'i,pos', lambda i: [(i, LOCAL, 'local-group', 0)] if i % 10 else []),
    'decision': ('i,candidateKey,candidate,acceptedName,acceptedKey,mapPos,pos', 'mapPos,pos', lambda i: [
        (i, 'zed', 'Zed', None, None, i - 1, 0), (i, '山', '山', 'Peak', 'peak', i - 1, 1),
        (i, 'a', 'A', 'Peak', 'peak', i - 1, 2)]),
}


def connect(path):
    db = sqlite3.connect(path)
    db.execute('PRAGMA foreign_keys=ON')
    db.execute('PRAGMA journal_mode=DELETE')
    return db


def rows(factory, start, stop):
    for i in range(start, stop):
        yield from factory(i)


def insert_batch(db, start, stop):
    with db:
        for table, (columns, _, factory) in TABLES.items():
            placeholders = ','.join('?' for _ in columns.split(','))
            db.executemany(f'INSERT INTO {table}({columns}) VALUES({placeholders})', rows(factory, start, stop))
        db.execute('UPDATE meta SET generation=generation+1')


class ClassificationSQLiteTest(unittest.TestCase):
    def check_reopen(self, db, count, generation):
        self.assertEqual(db.execute('PRAGMA integrity_check').fetchall(), [('ok',)])
        self.assertEqual(db.execute('PRAGMA foreign_key_check').fetchall(), [])
        self.assertEqual(db.execute('SELECT baseline,generation FROM meta').fetchall(), [(1, generation)])
        for table, (columns, order, factory) in TABLES.items():
            actual = db.execute(f'SELECT {columns} FROM {table} ORDER BY {order}')
            for expected, found in zip_longest(rows(factory, 1, count + 1), actual):
                if expected != found:
                    self.fail(f'{table} mismatch: expected {expected}, found {found}')

    def test_synthetic_scale(self):
        schema = SCHEMA.read_text(encoding='utf-8')
        # Discovery runs only a smoke test; invoke the script explicitly for the scale run.
        sizes = (10_000, 50_000, 100_000) if __name__ == '__main__' else (100,)
        for count in sizes:
            with self.subTest(count=count), TemporaryDirectory() as tmp:
                path = Path(tmp) / 'synthetic.candidate.db'
                start = perf_counter()
                generation = 1
                with closing(connect(path)) as db:
                    db.executescript(schema)
                    with db:
                        db.execute('INSERT INTO meta(singleton,baseline,generation) VALUES(1,1,1)')
                    for first in range(1, count + 1, 50_000):
                        insert_batch(db, first, min(first + 50_000, count + 1))
                        generation += 1
                written = perf_counter()
                with closing(connect(path)) as db:
                    self.assertEqual(db.execute('PRAGMA foreign_keys').fetchone(), (1,))
                    # Fail after cascade and generation update. Context manager must roll back both.
                    with self.assertRaises(sqlite3.IntegrityError), db:
                        db.execute('DELETE FROM imported WHERE i=1')
                        self.assertEqual(db.execute('SELECT count(*) FROM tag WHERE i=1').fetchone(), (0,))
                        self.assertEqual(db.execute('SELECT count(*) FROM decision WHERE i=1').fetchone(), (3,))
                        db.execute('UPDATE meta SET generation=generation+1')
                        db.execute("INSERT INTO label(i,id,pos) VALUES(1,'HD',0)")
                    with self.assertRaises(sqlite3.IntegrityError), db:
                        db.execute('UPDATE tag SET supportFrames=257 WHERE i=2')
                    with self.assertRaises(sqlite3.IntegrityError), db:
                        db.execute("UPDATE imported SET mediaKey='wrong' WHERE i=2")
                    # A single-row edit and its inverse after reopening the accumulated database.
                    for label in ('HD', 'TRAVEL'):
                        with db:
                            changed = db.execute('UPDATE excluded SET id=? WHERE i=?', (label, count))
                            self.assertEqual(changed.rowcount, 1)
                            db.execute('UPDATE meta SET generation=generation+1')
                            generation += 1
                with closing(connect(path)) as db:
                    self.check_reopen(db, count, generation)
                print(f'SQLite {sqlite3.sqlite_version} identities={count} db_bytes={path.stat().st_size} '
                      f'build_s={written - start:.3f} exercise_verify_s={perf_counter() - written:.3f}', flush=True)


if __name__ == '__main__':
    unittest.main()
