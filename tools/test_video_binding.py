"""Offline: synthetic files, fake frames, no model calls."""
from contextlib import redirect_stderr
from hashlib import sha256
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import Mock

from tools.analyze_video_visuals import analyze, incremental, plan
from tools.associate_video_copies import associate, scan, verify_linked
from tools.preview_video_classification_import import preview
from tools.video_queue import run_queue


class VideoBindingTest(TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory())).resolve()
        self.copy = self.root / 'clip.mp4'
        self.copy.write_bytes(b'abc')
        self.digest = sha256(b'abc').hexdigest()
        self.base = dict(mediaKey='test:1', name='clip.mp4', path='/Movies/clip.mp4', size=3, dateModified=100)
        self.inputs = dict(schemaVersion=1, videos=[self.base])
        self.row = dict(self.base, labels=[])
        self.config = dict(model='mock', digest='v1', frames=3)

    def test_manual_binding_before_decode_and_after_cache_reuse(self):
        linked, _ = associate(self.inputs, self.root, scan(self.root), {0: self.copy.name})
        row, = linked['videos']
        self.assertNotIn('sha256', row)
        self.assertEqual(row['desktopSha256'], self.digest)
        work = plan([row], self.root)
        tagger = Mock()
        tagger.tags.return_value = (set(), ())
        frames = Mock(return_value=[1, 2, 3])
        direct, = analyze(work, frames, tagger)
        self.assertNotIn('phoneSha256', direct)
        self.assertEqual(direct['desktopSha256'], self.digest)
        self.base['sha256'] = self.digest.upper()
        strong = plan([dict(row, sha256=self.base['sha256'])], self.root)
        checked, = analyze(strong, frames, tagger)
        self.assertEqual(checked['phoneSha256'], checked['desktopSha256'])
        with self.assertRaisesRegex(ValueError, 'conflicting'):
            plan([dict(row, sha256='0' * 64)], self.root, defer_digest=True)
        self.enterContext(redirect_stderr(StringIO()))
        db = self.root / 'cache.db'
        process = Mock(return_value=[direct])
        self.assertEqual(run_queue(work, self.config, process, db), [direct])
        self.copy.write_bytes(b'xyz')
        frames.reset_mock()
        with self.assertRaisesRegex(ValueError, 'SHA-256'):
            analyze(work, frames, tagger)
        frames.assert_not_called()
        with self.assertRaisesRegex(ValueError, 'SHA-256'):
            incremental(work, None, self.config, process)
        self.assertEqual(run_queue(plan([row], self.root, defer_digest=True), self.config, process, db), [])
        self.assertEqual(process.call_count, 1)

    def test_cross_batch_automatic_and_manual_claims(self):
        videos = [dict(self.base, mediaKey=str(i), path=f'/Movies/{i}/clip.mp4', size=i + 3) for i in range(51)]
        videos[50]['size'] = 3
        for auto in (False, True):
            if auto:
                for i in (0, 50):
                    videos[i]['sha256'] = self.digest
            for batch, index in [(1, 0), (2, 50)]:
                rows, report = associate(dict(schemaVersion=1, videos=videos), self.root, scan(self.root),
                                         {} if auto else {index: self.copy.name}, batch=batch)
                self.assertFalse(rows['videos'])
                self.assertEqual(report['records'][0]['status'], 'CONFLICT')

    def test_multiple_independent_linked_inputs(self):
        files = [self.root / f'linked{i}.json' for i in range(2)]
        for i, path in enumerate(files):
            row = dict(self.base, mediaKey=str(i), path=f'/Movies/{i}/clip.mp4',
                       desktopFile=self.copy.name, desktopSha256=self.digest)
            path.write_text(json.dumps(dict(schemaVersion=1, videos=[row])))
        with self.assertRaisesRegex(ValueError, 'multiple rows'):
            verify_linked(files, self.root)
        row['desktopFile'] = 'second.mp4'
        (self.root / row['desktopFile']).write_bytes(b'abc')
        files[1].write_text(json.dumps(dict(schemaVersion=1, videos=[row])))
        self.assertEqual(verify_linked(files, self.root), 2)
        self.copy.write_bytes(b'xyz')
        with self.assertRaisesRegex(ValueError, 'SHA-256'):
            verify_linked(files, self.root)

    def test_digest_mismatch_and_duplicate_precedence(self):
        other = 'b' * 64
        self.base['sha256'] = self.digest
        for key in ('test:1', 'old-key'):
            row = dict(self.row, mediaKey=key, phoneSha256=other, desktopSha256=other)
            result = dict(schemaVersion=1, results=[row])
            self.assertEqual(preview([self.base], result)['counts'], {'DIGEST_MISMATCH': 1})
            result['results'].append(self.row)
            self.assertEqual(preview([self.base], result)['counts'], {'DUPLICATE_RESULT': 2})
        for fields in [dict(phoneSha256=other), dict(phoneSha256=other, desktopSha256=self.digest),
                       dict(desktopSha256=''), dict(desktopSha256=None)]:
            with self.assertRaises(ValueError):
                preview([self.base], dict(schemaVersion=1, results=[dict(self.row, **fields)]))

    def test_open_tag_and_person_contract(self):
        uuid = '0123456789ab4def89ab0123456789ab'
        tag = dict(name='山', supportFrames=256)
        group = 'face-group-0001'
        valid = dict(self.row, personGroupCandidates=[group], visualAnalysis={'openTags': [tag, tag]})
        report = dict(schemaVersion=1, results=[valid], personGrouping=dict(scope=uuid),
                      reportId='01234567-89AB-4def-89ab-0123456789ab')
        self.assertEqual(preview([self.base], report)['counts'], {'MATCHED': 1})
        for tags in ([dict(tag, supportFrames=n)] for n in (0, 257, True, 1.0)):
            with self.assertRaises(ValueError):
                preview([self.base], dict(report, results=[dict(valid, visualAnalysis={'openTags': tags})]))
        for tags in ([tag] * 9, [dict(tag, name='😀' * 129)], [{}], None):
            with self.assertRaises(ValueError):
                preview([self.base], dict(report, results=[dict(valid, visualAnalysis={'openTags': tags})]))
        for groups in ([group, group], ['local-group'], [f'face-group-{i:04}' for i in range(65)], ['face-group-１２３４']):
            with self.assertRaises(ValueError):
                preview([self.base], dict(report, results=[dict(valid, personGroupCandidates=groups)]))
        for header in ({}, {'personGrouping': {}}, {'reportId': 'bad'},
                       {'reportId': '0' * 32, 'personGrouping': dict(scope=uuid)}):
            with self.assertRaises(ValueError):
                preview([self.base], dict(schemaVersion=1, results=[valid], **header))
