import json
from pathlib import Path
import unittest
from unittest.mock import patch

from tools.analyze_video_visuals import analyze, cached_analysis, main, plan
from tools.preview_video_classification_import import preview
from tools.visual_face_groups import group_faces
from tools.visual_video_tags import LocalVisualTagger, accepted_tags, frame_positions, sample_frames


class VisualExperimentTest(unittest.TestCase):
    def test_explicit_empty_and_mixed_replies_are_distinct_from_all_invalid(self):
        self.assertEqual(accepted_tags(dict(tags=[], openTags=[])), (set(), ()))
        self.assertEqual(accepted_tags(dict(tags=['GAME_HUD'], openTags=[None])), ({'GAME_HUD'}, ()))
        self.assertEqual(accepted_tags(dict(tags=['UNKNOWN'], openTags=['纸伞'])), (set(), ('纸伞',)))
        for reply in (dict(tags=['PRIVATE_INVALID']), dict(tags=[None, 42], openTags=[]),
                      dict(tags=[], openTags=['<invalid>', '123', '游戏界面']),
                      dict(tags=['STAGE'], openTags=[' '])):
            with self.subTest(reply=reply), self.assertRaisesRegex(ValueError, '^invalid visual tag response$'):
                accepted_tags(reply)

    def test_unusable_android_candidates_do_not_become_empty_successes(self):
        # Supplementary CJK letters occupy two UTF-16 code units each on Android.
        letter = '\U00020000'
        for invalid in ('- 纸伞', ' \u0301a', letter * 17, 'a\u200db', 'a\tb', '\ud800', ' ' * 256 + 'a'):
            with self.subTest(value=ascii(invalid)):
                with self.assertRaises(ValueError):
                    accepted_tags(dict(tags=[], openTags=[invalid]))
                self.assertEqual(accepted_tags(dict(tags=[], openTags=[invalid, '纸伞'])), (set(), ('纸伞',)))
                cached = dict(status='ANALYZED', sampledFrames=1, requestedFrames=1, tags=[],
                              openTags=[dict(name=invalid, supportFrames=1)])
                self.assertIsNone(cached_analysis(cached, 1))
        self.assertEqual(accepted_tags(dict(tags=[], openTags=[letter * 16, ' ３Ｄ　纸伞 '])),
                         (set(), (letter * 16, '3D 纸伞')))

    def test_tag_allowlist_and_sampling(self):
        self.assertEqual(accepted_tags({'tags': ['STAGE', 'ANIMATED_FRAME', 1], 'openTags': ['纸伞', '纸伞', '<姓名>']}), ({'ANIMATED_FRAME'}, ('纸伞',)))
        self.assertEqual(frame_positions(100, 3), [25, 50, 75])
        self.assertEqual(frame_positions(1, 5), [0])

    def test_nonseekable_video_falls_back_to_first_frame(self):
        from types import SimpleNamespace
        from unittest.mock import Mock

        frame = SimpleNamespace(size=1, shape=(32, 32, 3))
        first = Mock()
        first.isOpened.return_value = True
        first.get.return_value = 100
        first.set.return_value = False
        second = Mock()
        second.isOpened.return_value = True
        second.read.return_value = (True, frame)
        cv = SimpleNamespace(VideoCapture=Mock(side_effect=[first, second]),
                             CAP_PROP_FRAME_COUNT=1, CAP_PROP_POS_FRAMES=2)
        self.assertEqual(list(sample_frames(cv, Path('sample.mp4'), 3)), [frame])
        first.release.assert_called_once()
        second.release.assert_called_once()

    def test_rejects_remote_model_alias(self):
        with patch.object(LocalVisualTagger, 'request', return_value={'models': [
            {'name': 'alias:latest', 'remote_host': 'remote'}]}):
            with self.assertRaises(ValueError):
                LocalVisualTagger(None, 'alias:latest')

    def test_local_chat_request_only_keeps_known_tags(self):
        from types import SimpleNamespace
        cv = SimpleNamespace(imencode=lambda suffix, frame: (True, SimpleNamespace(tobytes=lambda: b'frame')))
        with patch.object(LocalVisualTagger, 'request', side_effect=[
            {'models': [{'name': 'sample:latest'}]},
            {'message': {'content': '{"tags":["ANIMATED_FRAME","STAGE"],"openTags":["猫耳"]}'}},
        ]) as request:
            tagger = LocalVisualTagger(cv, 'sample:latest')
            self.assertEqual(tagger.tags(object()), ({'ANIMATED_FRAME'}, ('猫耳',)))
        path, body = request.call_args.args
        self.assertEqual(path, '/api/chat')
        self.assertEqual(body['messages'][0]['images'], ['ZnJhbWU='])

    def test_incomplete_model_response_is_not_an_empty_vote(self):
        from unittest.mock import Mock
        cv = Mock()
        cv.imencode.return_value = True, Mock()
        cv.imencode.return_value[1].tobytes.return_value = b'frame'
        with patch.object(LocalVisualTagger, 'request', side_effect=[
            {'models': [{'name': 'sample:latest'}]},
            {'message': {'content': '{"tags":[]}'}},
            {'message': {'content': '{"tags":[],"openTags":[]}'}},
        ]):
            tagger = LocalVisualTagger(cv, 'sample:latest')
            with self.assertRaisesRegex(ValueError, 'invalid visual tag response'):
                tagger.tags(object())
            self.assertEqual(tagger.tags(object()), (set(), ()))

    def test_only_selected_local_paths(self):
        root = Path.cwd().resolve()
        for path in ('../outside.mp4', 'https://host/video.mp4', '/outside.mp4'):
            with self.subTest(path=path), self.assertRaises(ValueError):
                plan([{'desktopFile': path, 'mediaKey': 'sample'}], root)

    def test_rejects_reusing_desktop_video_for_distinct_rows(self):
        class FakePath:
            suffix = '.mp4'

            def is_relative_to(self, root):
                return True

            def is_file(self):
                return True

            def stat(self):
                from types import SimpleNamespace
                return SimpleNamespace(st_dev=1, st_ino=2, st_size=100)

        root = Path.cwd().resolve()
        with patch.object(type(root), 'resolve', return_value=FakePath()):
            with self.assertRaisesRegex(ValueError, 'multiple rows'):
                plan([{'desktopFile': 'a.mp4', 'mediaKey': 'a'},
                      {'desktopFile': 'b.mp4', 'mediaKey': 'b'}], root)

    def test_report_contains_only_tags_and_anonymous_ids(self):
        class Tagger:
            def tags(self, frame):
                return ({'ANIMATED_FRAME'} if frame == 'a' else set(), ('白发',))

        class Faces:
            def extract(self, frame):
                return [(1.0, 0.0)] if frame == 'a' else []

        hashed = patch('tools.analyze_video_visuals.desktop_digest', return_value='a' * 64)
        hashed.start()
        self.addCleanup(hashed.stop)
        rows = analyze([('first', {'mediaKey': 'one'}), ('second', {'mediaKey': 'two'}),
                        ('missing', {'mediaKey': 'three'})],
                       lambda path: ['a', 'b'] if path != 'missing' else [], Tagger(), Faces(), group_faces)
        self.assertEqual(rows[0]['desktopSha256'], 'a' * 64)
        self.assertNotIn('phoneSha256', rows[0])
        self.assertEqual(rows[0]['personGroupCandidates'], rows[1]['personGroupCandidates'])
        self.assertEqual(len(rows[0]['personGroupCandidates']), 1)
        self.assertEqual(rows[2]['personGroupCandidates'], [])
        self.assertEqual(rows[2]['visualAnalysis']['status'], 'NO_FRAMES')
        self.assertEqual(rows[0]['visualAnalysis']['status'], 'LIMITED_SAMPLE')
        self.assertEqual(rows[0]['visualAnalysis']['sampledFrames'], 2)
        self.assertEqual({x['id']: x['status'] for x in rows[0]['visualAnalysis']['tags']},
                         {'ANIMATED_FRAME': 'REVIEW'})
        self.assertEqual(rows[0]['visualAnalysis']['openTags'], [{'name': '白发', 'supportFrames': 2}])
        self.assertNotIn('1.0', json.dumps(rows))

    def test_cli_report_remains_compatible_with_matching_preview(self):
        from io import BytesIO
        from types import SimpleNamespace

        video = {'path': '/Movies/a.mp4', 'name': 'a.mp4', 'size': 100,
                 'dateModified': 123, 'mediaKey': 'sample', 'desktopFile': 'a.mp4'}
        result = {'mediaKey': 'sample', 'name': 'a.mp4', 'path': '/Movies/a.mp4',
                  'size': 100, 'dateModified': 123}
        output = BytesIO()
        cv = SimpleNamespace(error=RuntimeError)
        # Keep the bytes observable after the mocked file context exits.
        with patch('tools.analyze_video_visuals.desktop_digest', return_value='a' * 64), patch.dict('sys.modules', {'cv2': cv}), patch('sys.argv', [
            'visual', 'input.json', '.', 'output.json', '--model', 'sample:latest',
        ]), patch('tools.analyze_video_visuals.read_json', return_value=[video]), patch(
            'tools.analyze_video_visuals.plan', return_value=[('a.mp4', result)]
        ), patch('tools.analyze_video_visuals.LocalVisualTagger') as tagger, patch(
            'tools.analyze_video_visuals.sample_frames', return_value=[object()]
        ), patch.object(Path, 'exists', return_value=False), patch.object(Path, 'open') as opened:
            opened.return_value.__enter__.return_value = output
            tagger.return_value.tags.return_value = ({'ANIMATED_FRAME'}, ('盔甲',))
            main()
        report = json.loads(output.getvalue())
        self.assertEqual(preview([video], report)['counts'], {'MATCHED': 1})
        self.assertEqual(report['results'][0]['visualAnalysis']['tags'][0]['id'], 'ANIMATED_FRAME')
        self.assertNotIn('desktopFile', report['results'][0])
        self.assertNotIn('personGroupCandidates', report['results'][0])

    def test_bound_sha_rejects_replaced_copy_before_decoding(self):
        with patch('tools.analyze_video_visuals.desktop_digest', return_value='b' * 64):
            with self.assertRaisesRegex(ValueError, 'SHA-256'):
                analyze([('copy.mp4', {'_expectedDesktopSha256': 'a' * 64})],
                        lambda _: self.fail('must not decode replaced copy'), None)

    def test_no_single_video_or_transitive_groups(self):
        groups = group_faces({'a': [(1, 0)], 'b': [(1, 1)], 'c': [(0, 1)]})
        self.assertTrue(groups['a'])
        self.assertEqual(groups['a'], groups['b'])
        self.assertEqual(groups['c'], [])


if __name__ == '__main__':
    unittest.main()
