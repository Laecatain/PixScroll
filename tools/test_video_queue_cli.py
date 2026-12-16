"""End-to-end checks with synthetic files, decoder and model."""
from contextlib import redirect_stderr
from hashlib import sha256
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

from tools import analyze_video_visuals as cli
from tools.test_adaptive_frames import Capture, fake_cv


class QueueCliTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.manifest = self.root / 'input.json'
        rows = []
        for name in ['a.mp4', 'b.mp4']:
            data = name.encode()
            (self.root / name).write_bytes(data)
            rows.append(dict(name=name, mediaKey=name, path='/Movies/' + name, size=len(data),
                             desktopFile=name, sha256=sha256(data).hexdigest()))
        self.manifest.write_text(json.dumps(rows))
        self.queue = ['--queue', str(self.root / 'progress.db')]
        self.cv = fake_cv(Capture(30), Capture(30))
        self.cv.error = RuntimeError
        self.enterContext(patch.dict('sys.modules', {'cv2': self.cv}))
        self.tagger = Mock(digest='test-digest')
        self.tagger.tags.return_value = ({'ANIMATED_FRAME'}, ())
        self.enterContext(patch.object(cli, 'LocalVisualTagger', return_value=self.tagger))
        self.log = self.enterContext(redirect_stderr(StringIO()))

    def invoke(self, output, *args):
        path = self.root / output
        with patch('sys.argv', ['visual', str(self.manifest), str(self.root), str(path), '--model', 'test', *args]):
            cli.main()
        return json.loads(path.read_bytes())

    def test_adaptive_resume_previous_and_default_fixed(self):
        report = self.invoke('one.json', '--adaptive', *self.queue)
        self.assertEqual('adaptive-v1', report['incrementalConfig']['sampling'])
        self.assertEqual(2, len(report['results']))
        for row in report['results']:
            self.assertEqual(1, row['visualAnalysis']['requestedFrames'])
            self.assertEqual('ANALYZED', row['visualAnalysis']['status'])
        self.assertEqual(report, self.invoke('two.json', '--adaptive', *self.queue))
        self.assertEqual(report, self.invoke('three.json', '--adaptive', '--previous', str(self.root / 'one.json')))
        self.assertEqual(2, self.tagger.tags.call_count)
        with patch.object(cli, 'sample_frames', return_value=[1, 2, 3]) as fixed:
            default = self.invoke('fixed.json', *self.queue)
            self.assertNotIn('sampling', default['incrementalConfig'])
            self.assertEqual(3, default['results'][0]['visualAnalysis']['requestedFrames'])
            self.assertEqual(2, fixed.call_count)

    def test_bad_digest_isolated_and_all_fail_no_report(self):
        (self.root / 'a.mp4').write_bytes(b'xxxxx')
        report = self.invoke('one.json', '--adaptive', *self.queue)
        self.assertEqual(['b.mp4'], [row['mediaKey'] for row in report['results']])
        (self.root / 'b.mp4').write_bytes(b'yyyyy')
        with self.assertRaises(SystemExit) as error:
            self.invoke('two.json', '--adaptive', *self.queue)
        self.assertEqual(2, error.exception.code)
        self.assertFalse((self.root / 'two.json').exists())
        self.assertIn('no usable results', self.log.getvalue())

    def test_conflicting_flags_and_paths(self):
        for flags in [self.queue + ['--previous', 'old.json'],
                      self.queue + ['--face-detector', 'a', '--face-recognizer', 'b'],
                      ['--queue', str(self.manifest)], ['--queue', str(self.root / 'out.db')]]:
            with self.subTest(flags=flags), self.assertRaises(SystemExit):
                self.invoke('out.db', *flags)
        self.assertFalse((self.root / 'out.db').exists())
        self.assertFalse((self.root / 'progress.db').exists())
        self.tagger.tags.assert_not_called()


if __name__ == '__main__':
    unittest.main()
