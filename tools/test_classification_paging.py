"""Shared debug page SQL on synthetic SQLite data. Run directly for 10k/50k/100k."""
import sqlite3
import unittest
from contextlib import closing
from time import perf_counter

if __package__:
    from .test_classification_sqlite import LOCAL, SCHEMA, SCOPE, connect, insert_batch
else:
    from test_classification_sqlite import LOCAL, SCHEMA, SCOPE, connect, insert_batch


PAGE = SCHEMA.with_name('page.sql').read_text(encoding='utf-8')


def query(after=-1, limit=101, fixed=(), accepted=(), group=('', '')):
    sql = PAGE
    args = [str(after)]
    for marker, values in [('fixed', fixed), ('open', accepted)]:
        sql = sql.replace(f'/*{marker}*/NULL', ','.join('?' for _ in values) or 'NULL')
        args.extend([str(len(values)), *values, str(len(values))])
    # Match Android rawQuery: numeric arguments are also strings.
    return sql, [*args, group[0], *group, *group, str(limit)]


def populate(db, count):
    db.executescript(SCHEMA.read_text(encoding='utf-8'))
    db.execute('INSERT INTO meta VALUES(1,NULL,1,1)')
    for start in range(1, count + 1, 50_000):
        insert_batch(db, start, min(count + 1, start + 50_000))


class ClassificationPagingTest(unittest.TestCase):
    def test_effective_filters(self):
        with closing(connect(':memory:')) as db:
            populate(db, 10)
            db.execute('DELETE FROM person_override WHERE i=1')
            db.execute('DELETE FROM excluded WHERE i IN (1,2)')
            db.execute("INSERT INTO decision VALUES(2,'b','B','Lake','lake',1,3)")
            db.execute("INSERT INTO tag VALUES(2,'pending','Pending',1,2)")
            db.execute('UPDATE imported SET pos=5000000000 WHERE i=1')

            def ids(**filters):
                return [row[1] for row in db.execute(*query(**filters))]

            report = (SCOPE, 'face-group-0001')
            local = (LOCAL, 'local-group')
            self.assertEqual(ids(group=report), ['test:1'])  # 10 has an empty override
            self.assertEqual(ids(group=(LOCAL, report[1])), [])
            self.assertEqual(ids(group=local), [f'test:{i}' for i in range(2, 10)])
            self.assertEqual(ids(fixed=('TRAVEL', 'HD')), ['test:2', 'test:1'])
            self.assertEqual(ids(fixed=('HD', 'ACTION')), [])
            self.assertEqual(ids(accepted=('peak', 'lake')), ['test:2'])
            self.assertEqual(ids(accepted=('peak', 'zed')), [])  # rejected; duplicate Peak isn't two keys
            self.assertEqual(ids(accepted=('山',)), [])  # candidate renamed, not accepted as-is
            self.assertEqual(ids(accepted=('pending',)), [])
            self.assertEqual(ids(fixed=('HD', 'TRAVEL'), accepted=('peak',), group=local), ['test:2'])
            self.assertEqual(ids(after=4_999_999_999), ['test:1'])
            self.assertEqual(ids(after=5_000_000_000), [])

    def test_keyset_scale(self):
        sizes = (10_000, 50_000, 100_000) if __name__ == '__main__' else (301,)
        for count in sizes:
            with self.subTest(count=count), closing(connect(':memory:')) as db:
                populate(db, count)
                filters = dict(fixed=('HD',), accepted=('peak',), group=(LOCAL, 'local-group'))
                sql, args = query(**filters)
                plan = [r[-1] for r in db.execute('EXPLAIN QUERY PLAN ' + sql, args)]
                self.assertTrue(any('pos>?' in step for step in plan), plan)
                self.assertFalse(any('TEMP B-TREE FOR ORDER BY' in step for step in plan), plan)
                start = perf_counter()
                expected = (i for i in range(1, count + 1) if i % 10)
                after, pages, seen = -1, 0, 0
                while True:
                    rows = db.execute(*query(after, **filters)).fetchall()
                    pages += 1
                    for row in rows[:100]:
                        i = next(expected)
                        self.assertEqual(row, (i - 1, f'test:{i}', f'clip{i}.mp4', f'/synthetic/clip{i}.mp4',
                                               5_000_000_000 + i, 100 + i))
                        seen += 1
                    if len(rows) <= 100:
                        break
                    after = rows[99][0]
                self.assertIsNone(next(expected, None))
                self.assertEqual(pages, (seen + 99) // 100)
                print(f'SQLite {sqlite3.sqlite_version} identities={count} matches={seen} pages={pages} '
                      f'query_verify_s={perf_counter() - start:.3f}', flush=True)


if __name__ == '__main__':
    unittest.main()
