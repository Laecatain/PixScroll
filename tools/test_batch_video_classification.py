"""Batch CLI regression tests using only temporary synthetic data."""
from contextlib import redirect_stderr, redirect_stdout
from hashlib import sha256
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import Mock, patch

from tools import batch_video_classification as batch


class BatchTest(TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.manifest = self.root / 'input.json'
        self.queue = self.root / 'test.db'
        self.out = self.root / 'batch'
        self.index = self.out / 'index.json'
        self.rows = []
        for i in range(51):
            name = f'视频-{i:03}.mp4'
            self.rows.append(dict(uri=str(i), name=name, folderPath='/DCIM/' + name,
                                  size=1, dateModified=42, desktopFile=name))
        self.enterContext(redirect_stdout(StringIO()))
        self.log = self.enterContext(redirect_stderr(StringIO()))

    def run_cli(self, mode, out=None):
        args = [mode]
        if mode != 'verify':
            args.append(str(self.manifest))
        if mode == 'visual':
            args.extend([str(self.root), '--queue', str(self.queue), '--model', 'local', '--adaptive'])
        return batch.main(args + [str(out or self.out)])

    def save(self):
        self.manifest.write_bytes(batch.encode(dict(schemaVersion=1, videos=self.rows)))

    def test_exact_byte_object_and_row_boundaries(self):
        header = dict(schemaVersion=1, classifierVersion=batch.CLASSIFIER_VERSION)
        rows = list(map(batch.classify, self.rows[:3]))
        rows[0]['labels'][0]['evidence'] = ['{中文字}"\\']
        exact = next(batch.packages(header, rows[:2]))
        for option, limit in [('MAX_JSON_BYTES', len(exact)),
                              ('MAX_JSON_OBJECTS', batch.objects(json.loads(exact))),
                              ('MAX_VIDEO_ROWS', 2)]:
            with self.subTest(option=option), patch.object(batch, option, limit):
                parts = list(batch.packages(header, rows))
                self.assertEqual(exact, parts[0])
                self.assertEqual([2, 1], [len(json.loads(p)['results']) for p in parts])
        with patch.object(batch, 'MAX_JSON_BYTES', len(exact) - 1):
            self.assertEqual(2, len(list(batch.packages(header, rows[:2]))))
        with patch.object(batch, 'MAX_JSON_OBJECTS', 1), self.assertRaises(ValueError):
            list(batch.packages(header, rows))

    def test_rules_integrity_and_no_overwrite(self):
        self.save()
        with patch.object(batch, 'MAX_JSON_OBJECTS', 101):
            self.assertEqual(0, self.run_cli('rules'))
        self.assertEqual(0, self.run_cli('verify'))
        old = self.index.read_bytes()
        index = json.loads(old)
        self.assertGreater(len(index['parts']), 1)
        self.assertEqual(51, index['resultRows'])
        for entry in index['parts']:
            raw = (self.out / entry['file']).read_bytes()
            self.assertEqual((len(raw), sha256(raw).hexdigest()), (entry['bytes'], entry['sha256']))
            report = json.loads(raw)
            self.assertEqual({'MATCHED': entry['rows']}, batch.preview(self.rows, report, require_labels=True)['counts'])
        for target in (self.manifest, self.out):
            with self.assertRaises(SystemExit):
                self.run_cli('rules', target)
        self.assertEqual(old, self.index.read_bytes())
        for field, value in [('file', '../input.json'), ('bytes', True), ('objects', 0), ('rows', 0)]:
            bad = json.loads(old)
            bad['parts'][0][field] = value
            self.index.write_bytes(batch.encode(bad))
            with self.assertRaises(ValueError):
                batch.verify(self.out)
        self.index.write_bytes(old)
        part = self.out / index['parts'][0]['file']
        part.write_bytes(part.read_bytes() + b' ')
        with self.assertRaisesRegex(ValueError, 'Digest'):
            batch.verify(self.out)
        part.rename(self.root / 'moved.json')
        with self.assertRaisesRegex(ValueError, 'Missing'):
            batch.verify(self.out)

    def test_no_index_on_late_failure(self):
        self.rows[-1]['height'] = 'invalid'
        self.save()
        with patch.object(batch, 'MAX_JSON_OBJECTS', 40), self.assertRaises(SystemExit):
            self.run_cli('rules')
        self.assertTrue((self.out / 'part-00001.json').is_file())
        self.assertFalse(self.index.exists())

    def test_global_duplicates_and_android_limits(self):
        for row in self.rows:
            (self.root / row['desktopFile']).write_bytes(b'x')
        original = self.rows[-1]
        prior = self.rows[-2]
        for update in [dict(uri=prior['uri']), dict(folderPath=prior['folderPath'], name=prior['name']),
                       dict(desktopFile=prior['desktopFile']), dict(size=2**63), dict(uri='😀' * 4097),
                       dict(name='😀' * 513, folderPath='/' + '😀' * 513), dict(dateModified=0)]:
            with self.subTest(update=list(update)):
                self.rows[-1] = dict(original, **update)
                self.save()
                with self.assertRaises(SystemExit):
                    self.run_cli('visual', self.root / f'bad-{len(list(self.root.iterdir()))}')
                self.assertFalse(self.queue.exists())
        self.assertIn('cannot be assigned to multiple rows', self.log.getvalue())
        self.assertIn('Duplicate media key', self.log.getvalue())
        with self.assertRaises(SystemExit):
            self.run_cli('visual', self.queue)
        self.assertFalse(self.queue.exists())

    def test_visual_batches_failures_and_resume(self):
        for row in self.rows:
            (self.root / row['desktopFile']).write_bytes(b'x')
        self.rows[-1]['sha256'] = '0' * 64
        self.save()
        tagger = Mock(digest='digest')
        tagger.tags.return_value = ({'GAME_HUD'}, ())
        self.enterContext(patch.dict('sys.modules', {'cv2': Mock()}))
        self.enterContext(patch.object(batch.visual, 'LocalVisualTagger', return_value=tagger))
        sampler = self.enterContext(patch.object(batch.visual, 'adaptive_frames',
                                                 side_effect=[[], [1]] + [[1, 2, 3]] * 48))
        with patch.object(batch, 'run_queue', wraps=batch.run_queue) as queue:
            self.assertEqual(1, self.run_cli('visual'))
            self.assertEqual([50, 1], [len(c.args[0]) for c in queue.call_args_list])
        self.assertEqual(1, self.run_cli('verify'))
        part = json.loads((self.out / 'part-00001.json').read_bytes())
        self.assertEqual(3, part['visualPipelineVersion'])
        self.assertEqual(3, part['incrementalConfig']['pipeline'])
        index = batch.verify(self.out)
        self.assertEqual(2, index['missingRows'])
        self.assertEqual(['empty', 'partial'] + ['done'] * 48 + ['failed'], index['states'])
        index['states'][0], index['states'][-1] = index['states'][-1], index['states'][0]
        self.index.write_bytes(batch.encode(index))
        with self.assertRaisesRegex(ValueError, 'metadata mismatch'):
            batch.verify(self.out)
        index['states'][1], index['states'][2] = index['states'][2], index['states'][1]
        index['statesSha256'] = sha256(batch.encode(index['states'])).hexdigest()
        self.index.write_bytes(batch.encode(index))
        with self.assertRaisesRegex(ValueError, 'inconsistent'):
            batch.verify(self.out)
        self.rows[-1]['sha256'] = sha256(b'x').hexdigest()
        self.save()
        sampler.side_effect = [[1, 2, 3]] * 3
        retry = self.root / 'retry'
        self.assertEqual(0, self.run_cli('visual', retry))
        self.assertEqual({'reused': 48, 'done': 3}, batch.verify(retry)['counts'])
        self.assertEqual(53, sampler.call_count)
        self.rows = [dict(self.rows[0], sha256='0' * 64)]
        self.save()
        with self.assertRaises(SystemExit):
            self.run_cli('visual', self.root / 'empty')
        self.assertFalse((self.root / 'empty' / 'index.json').exists())
