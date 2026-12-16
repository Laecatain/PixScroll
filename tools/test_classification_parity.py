"""Desktop half of ClassificationParityTest: python -B tools/test_classification_parity.py.

Only the synthetic single-URI trace below: exact inventory hits, ASCII tag keys,
empty person override rather than random local group creation. Not an Android driver test.
"""
import hashlib
import json
import sqlite3
import unittest
import uuid
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory


SRC = Path(__file__).resolve().parents[1] / 'app/src'
SCHEMA = SRC / 'debug/resources/classification/prototype.sql'
FIXTURES = SRC / 'testDebug/resources/classification/parity'
IDENTITY = ('uri', 'name', 'folderPath', 'size', 'dateModified')


def fixture(name):
    # Universal newlines, no trailing newline, just like the JVM report stream.
    return (FIXTURES / f'{name}.json').read_text(encoding='utf-8').rstrip()


def connect(path):
    db = sqlite3.connect(path)
    db.execute('PRAGMA foreign_keys=ON')
    return db


def import_report(db, name):
    raw = fixture(name)
    report = json.loads(raw)
    row, = report['results']
    identity = tuple(row[k] for k in IDENTITY)
    db.execute('INSERT OR IGNORE INTO identity(mediaKey,name,path,size,dateModified) VALUES(?,?,?,?,?)', identity)
    i, = db.execute('SELECT i FROM identity WHERE mediaKey=? AND name=? AND path=? AND size=? AND dateModified=?',
                    identity).fetchone()
    # Unscoped refresh preserves reported membership only for the exact identity.
    if 'personGrouping' in report:
        scope = str(uuid.UUID(bytes=hashlib.sha256(raw.encode()).digest()[:16]))
        groups = [(scope, group) for group in row['personGroupCandidates']]
    else:
        groups = db.execute('SELECT scope,localId FROM reported_group WHERE i=? ORDER BY pos', (i,)).fetchall()
    db.execute('DELETE FROM imported WHERE mediaKey=?', (row['uri'],))
    db.execute('INSERT INTO imported VALUES(?,?,0)', (i, row['uri']))
    for pos, label in enumerate(row['labels']):
        db.execute('INSERT INTO label VALUES(?,?,?)', (i, label['id'], pos))
    for pos, group in enumerate(groups):
        db.execute('INSERT INTO reported_group VALUES(?,?,?,?)', (i, *group, pos))
    for pos, tag in enumerate(row['visualAnalysis']['openTags']):
        db.execute('INSERT INTO tag VALUES(?,?,?,?,?)',
                   (i, tag['name'].lower(), tag['name'], tag['supportFrames'], pos))
    return i


def snapshot(db):
    """Reconstruct ordered v1 arrays from persisted rows, including non-imported owners."""
    identities = {i: dict(zip(IDENTITY, fields)) for i, *fields in db.execute(
        'SELECT i,mediaKey,name,path,size,dateModified FROM identity')}
    result = dict(schemaVersion=1, classifications=[], corrections=[])
    for i, in db.execute('SELECT i FROM imported ORDER BY pos'):
        labels = [label for label, in db.execute('SELECT id FROM label WHERE i=? ORDER BY pos', (i,))]
        groups = [dict(reportId=scope, id=local) for scope, local in db.execute(
            'SELECT scope,localId FROM reported_group WHERE i=? ORDER BY pos', (i,))]
        tags = [dict(name=name, supportFrames=count) for name, count in db.execute(
            'SELECT name,supportFrames FROM tag WHERE i=? ORDER BY pos', (i,))]
        row = dict(identities[i], labels=labels, personGroups=groups)
        if tags:
            row['openTags'] = tags
        result['classifications'].append(row)
    for i, in db.execute('SELECT i FROM excluded GROUP BY i,mapPos ORDER BY mapPos'):
        labels = [label for label, in db.execute('SELECT id FROM excluded WHERE i=? ORDER BY pos', (i,))]
        result['corrections'].append(dict(identities[i], labels=labels))
    for i, in db.execute('SELECT i FROM person_override ORDER BY pos'):
        groups = [dict(reportId=scope, id=local) for scope, local in db.execute(
            'SELECT scope,localId FROM override_group WHERE i=? ORDER BY pos', (i,))]
        result.setdefault('personCorrections', []).append(dict(identities[i], personGroups=groups))
    for i, in db.execute('SELECT i FROM decision GROUP BY i,mapPos ORDER BY mapPos'):
        decisions = []
        for candidate, accepted in db.execute('SELECT candidate,acceptedName FROM decision WHERE i=? ORDER BY pos', (i,)):
            choice = dict(candidate=candidate)
            if accepted is not None:
                choice['acceptedName'] = accepted
            decisions.append(choice)
        result.setdefault('openLabelDecisions', []).append(dict(identities[i], decisions=decisions))
    return result


class ClassificationParityTest(unittest.TestCase):
    maxDiff = None

    def check_reopen(self, name):
        with closing(connect(self.path)) as db:
            self.assertEqual(db.execute('PRAGMA foreign_keys').fetchone(), (1,))
            self.assertEqual(db.execute('PRAGMA foreign_key_check').fetchall(), [])
            self.assertEqual(db.execute('PRAGMA integrity_check').fetchall(), [('ok',)])
            self.assertEqual(snapshot(db), json.loads(fixture(name)))
            self.assertEqual(db.execute('''SELECT i FROM decision WHERE candidateKey != lower(candidate)
                OR acceptedKey IS NOT lower(acceptedName)''').fetchall(), [])
            for i, in db.execute('SELECT i FROM imported'):
                visible_hd = db.execute('''SELECT id FROM label l WHERE i=? AND id='HD' AND NOT EXISTS
                    (SELECT 1 FROM excluded e WHERE e.i=l.i AND e.id=l.id)''', (i,)).fetchall()
                self.assertEqual(bool(visible_hd), name in ('imported', 'reused'))
                groups = db.execute('''SELECT localId FROM reported_group r WHERE i=? AND NOT EXISTS
                    (SELECT 1 FROM person_override o WHERE o.i=r.i)
                    UNION ALL SELECT localId FROM override_group WHERE i=?''', (i, i)).fetchall()
                self.assertEqual(groups, [] if name in ('edited', 'refreshed') else [('face-group-0001',)])
                pending = db.execute('''SELECT name FROM tag t WHERE i=? AND NOT EXISTS
                    (SELECT 1 FROM decision d WHERE d.i=t.i AND d.candidateKey=t.key) ORDER BY pos''', (i,))
                expected = {'edited': [], 'refreshed': ['Lake']}.get(name, ['Peak', 'Mist'])
                self.assertEqual([tag for tag, in pending], expected)

    def test_corrections_survive_refresh_reuse_and_clear(self):
        with TemporaryDirectory() as tmp:
            self.path = Path(tmp) / 'parity.candidate.db'
            with closing(connect(self.path)) as db, db:
                db.executescript(SCHEMA.read_text(encoding='utf-8'))
                db.execute('INSERT INTO meta(singleton,baseline,generation) VALUES(1,1,1)')
                i = import_report(db, 'first')
            self.check_reopen('imported')
            exclude = "INSERT INTO excluded VALUES(?,'HD',0,0)"
            with closing(connect(self.path)) as db, db:
                db.execute(exclude, (i,))
            self.check_reopen('excluded')
            with closing(connect(self.path)) as db, db:
                db.execute("DELETE FROM excluded WHERE i=? AND id='HD'", (i,))
            self.check_reopen('imported')
            with closing(connect(self.path)) as db, db:
                db.execute(exclude, (i,))
                for pos, (key, accepted) in enumerate([('peak', 'Hill'), ('mist', None)]):
                    changed = db.execute('''INSERT INTO decision SELECT i,key,name,?,lower(?),0,?
                        FROM tag WHERE i=? AND key=?''', (accepted, accepted, pos, i, key))
                    self.assertEqual(changed.rowcount, 1)
                changed = db.execute("""UPDATE decision SET acceptedName='Lake',acceptedKey='lake'
                    WHERE i=? AND acceptedKey='hill'""", (i,))
                self.assertEqual(changed.rowcount, 1)
                # Removing the last group leaves the parent override, not a missing override.
                db.execute('INSERT INTO person_override SELECT i,0 FROM reported_group WHERE i=?', (i,))
            self.check_reopen('edited')
            with closing(connect(self.path)) as db, self.assertRaises(sqlite3.IntegrityError), db:
                import_report(db, 'refresh')
                self.assertEqual(db.execute('SELECT name FROM tag WHERE i=? ORDER BY pos', (i,)).fetchall(),
                                 [('MIST',), ('Lake',)])
                db.execute('UPDATE tag SET supportFrames=257 WHERE i=?', (i,))
            self.check_reopen('edited')
            with closing(connect(self.path)) as db, db:
                self.assertEqual(import_report(db, 'refresh'), i)
            self.check_reopen('refreshed')
            with closing(connect(self.path)) as db, db:
                self.assertNotEqual(import_report(db, 'reuse'), i)
            self.check_reopen('reused')
            with closing(connect(self.path)) as db, db:
                db.execute('DELETE FROM imported')
            self.check_reopen('orphans')
            with closing(connect(self.path)) as db, db:
                self.assertEqual(import_report(db, 'first'), i)
            self.check_reopen('edited')


if __name__ == '__main__':
    unittest.main()
