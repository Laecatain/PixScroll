"""Desktop SQLite order checks and process death. Android PrototypeStore.open refuses journal sidecars."""

import multiprocessing
import os
import unittest
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory

from tools import test_classification_sqlite as fixture

CHECK_ORDER = fixture.SCHEMA.with_name('check_order.sql').read_text(encoding='utf-8')


def _interrupt_writer(path, commit):
    db = fixture.connect(path)
    db.execute('PRAGMA synchronous=FULL')
    if (db.execute('PRAGMA journal_mode').fetchone() != ('delete',)
            or db.execute('PRAGMA synchronous').fetchone() != (2,)
            or db.execute('PRAGMA foreign_keys').fetchone() != (1,)):
        raise RuntimeError('Unexpected transaction settings')
    # Force dirty pages out of the pager before COMMIT, even for this small fixture.
    db.execute('PRAGMA cache_size=12')
    db.execute('PRAGMA cache_spill=ON')
    db.execute('BEGIN EXCLUSIVE')
    db.execute('UPDATE meta SET generation=generation+1')
    for table in ('imported', 'excluded', 'person_override', 'decision', 'identity'):
        db.execute(f'DELETE FROM {table} WHERE i>100')
    if commit:
        db.commit()
    os._exit(73)  # Deliberately skip connection cleanup and implicit rollback.


class ClassificationSQLiteRecoveryTest(unittest.TestCase):
    def test_order_integrity(self):
        with closing(fixture.connect(':memory:')) as db:
            db.executescript(fixture.SCHEMA.read_text(encoding='utf-8'))
            self.assertEqual(db.execute(CHECK_ORDER).fetchone(), (0,))
            db.execute('INSERT INTO meta(singleton,baseline,generation) VALUES(1,1,1)')
            fixture.insert_batch(db, 1, 3)
            # Position 10 belongs to different identities in the two independent maps.
            with db:
                db.execute('UPDATE excluded SET mapPos=10 WHERE i=1')
                db.execute("INSERT INTO excluded VALUES(1,'HD',10,3)")
                db.execute('UPDATE decision SET mapPos=10 WHERE i=2')
                db.execute('UPDATE decision SET pos=7 WHERE i=1 AND pos=2')
            self.assertEqual(db.execute(CHECK_ORDER).fetchone(), (0,))

            invalid = [f'UPDATE {table} SET pos=0.5 WHERE i=1 AND pos=0'
                       for table in fixture.TABLES if table != 'identity']
            for table in ('excluded', 'decision'):
                invalid.extend([
                    f'UPDATE {table} SET mapPos=0.5 WHERE i=1',
                    f'UPDATE {table} SET mapPos=99 WHERE i=1 AND pos=0',
                    f'UPDATE {table} SET mapPos=10',
                ])
            for sql in invalid:
                with self.subTest(sql=sql):
                    try:
                        db.execute(sql)
                        self.assertEqual(db.execute('PRAGMA integrity_check').fetchall(), [('ok',)])
                        self.assertEqual(db.execute(CHECK_ORDER).fetchone(), (1,))
                    finally:
                        db.rollback()

    def test_interrupted_transaction(self):
        for commit in (False, True):
            with self.subTest(commit=commit), TemporaryDirectory() as tmp:
                path = Path(tmp) / 'synthetic.candidate.db'
                journal = Path(str(path) + '-journal')
                with closing(fixture.connect(path)) as db:
                    db.executescript(fixture.SCHEMA.read_text(encoding='utf-8'))
                    db.execute('INSERT INTO meta(singleton,baseline,generation) VALUES(1,1,1)')
                    fixture.insert_batch(db, 1, 201)
                original = path.read_bytes()
                writer = multiprocessing.get_context('spawn').Process(target=_interrupt_writer, args=(path, commit))
                writer.start()
                try:
                    writer.join(30)
                    self.assertEqual(writer.exitcode, 73)
                finally:
                    if writer.is_alive():
                        writer.kill()
                        writer.join()
                    writer.close()

                # Inspect before the first SQLite read can recover the database.
                if not commit:
                    self.assertGreater(journal.stat().st_size, 512)
                    self.assertTrue(path.read_bytes() != original, 'No dirty database pages were spilled')
                else:
                    self.assertFalse(journal.exists())
                with closing(fixture.connect(path)) as db:
                    # Check integrity, foreign keys, generation and all nine tables in order.
                    fixture.ClassificationSQLiteTest().check_reopen(db, 100 if commit else 200, 3 if commit else 2)
                    self.assertEqual(db.execute(CHECK_ORDER).fetchone(), (0,))
                self.assertFalse(journal.exists())


if __name__ == '__main__':
    unittest.main()
