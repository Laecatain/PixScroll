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
from tools.visual_video_tags import accepted_tags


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

    def test_invalid_frame_aborts_video_and_only_failed_item_retries(self):
        def respond(frame):
            return accepted_tags(dict(tags=frame, openTags=[]))

        self.tagger.tags.side_effect = respond
        with patch.object(cli, 'sample_frames', side_effect=[
            [['GAME_HUD'], ['PRIVATE_INVALID'], []], [[], [], []],
        ]):
            first = self.invoke('first.json', *self.queue)
        self.assertEqual(['b.mp4'], [r['mediaKey'] for r in first['results']])
        self.assertEqual([], first['results'][0]['visualAnalysis']['tags'])
        self.assertIn('failed=1', self.log.getvalue())
        self.assertNotIn('PRIVATE_INVALID', self.log.getvalue())
        self.assertNotIn(b'PRIVATE_INVALID', (self.root / 'progress.db').read_bytes())
        with patch.object(cli, 'sample_frames', return_value=[['GAME_HUD'], [], []]) as sampler:
            retry = self.invoke('retry.json', *self.queue)
            self.assertEqual(retry, self.invoke('resume.json', *self.queue))
            sampler.assert_called_once()
        self.assertEqual(['a.mp4', 'b.mp4'], [r['mediaKey'] for r in retry['results']])
        self.assertEqual('GAME_HUD', retry['results'][0]['visualAnalysis']['tags'][0]['id'])
        self.assertEqual(first['results'][0], retry['results'][1])

    def test_previous_ignores_old_empty_results_and_reuses_new_ones(self):
        self.tagger.tags.return_value = (set(), ())
        with patch.object(cli, 'sample_frames', return_value=[1, 2, 3]) as sampler:
            old = self.invoke('initial.json')
            old['incrementalConfig']['pipeline'] = old['visualPipelineVersion'] = 2
            previous = self.root / 'old.json'
            previous.write_text(json.dumps(old), encoding='utf-8')
            sampler.reset_mock()
            fresh = self.invoke('fresh.json', '--previous', str(previous))
            self.assertEqual(2, sampler.call_count)
            self.assertEqual(3, fresh['visualPipelineVersion'])
            self.assertEqual(3, fresh['incrementalConfig']['pipeline'])
            self.assertEqual(fresh, self.invoke('again.json', '--previous', str(self.root / 'fresh.json')))
            self.assertEqual(2, sampler.call_count)
            inconsistent = self.root / 'inconsistent.json'
            inconsistent.write_text(json.dumps(dict(fresh, visualPipelineVersion=2)), encoding='utf-8')
            self.assertEqual(fresh, self.invoke('rechecked.json', '--previous', str(inconsistent)))
            self.assertEqual(4, sampler.call_count)

    def test_previous_reanalyzes_only_the_row_missing_open_tags(self):
        with patch.object(cli, 'sample_frames', return_value=[1, 2, 3]) as sampler:
            previous = self.invoke('initial.json')
            del previous['results'][0]['visualAnalysis']['openTags']
            damaged = self.root / 'damaged.json'
            damaged.write_text(json.dumps(previous), encoding='utf-8')
            sampler.reset_mock()
            self.tagger.tags.return_value = (set(), ('纸伞',))
            fresh = self.invoke('fresh.json', '--previous', str(damaged))
            sampler.assert_called_once()
        first, second = fresh['results']
        self.assertEqual([dict(name='纸伞', supportFrames=3)], first['visualAnalysis']['openTags'])
        self.assertEqual([], second['visualAnalysis']['openTags'])
        self.assertEqual(previous['results'][1], second)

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
