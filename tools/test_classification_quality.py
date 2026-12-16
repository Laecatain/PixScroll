"""Synthetic diagnostics only. No video, model, phone or network is involved."""
from pathlib import Path
import unittest

from tools.analyze_video_visuals import analyze
from tools.classify_video_manifest import CLASSIFIER_VERSION, classify
from tools.preview_video_classification_import import preview
from tools.video_manifest_io import read_json
from tools.visual_video_tags import accepted_tags


# Deliberately balanced stress groups, not a sample of the user's library.
# Expected fixed IDs are assigned by scenario; UNKNOWN is an abstention.
RULE_CASES = {
    'control': [
        ('番剧_S01E01_中字.mp4', 'ANIMATION ANIME_SERIES SUBTITLED'),
        ('Live Action.mp4', 'LIVE_ACTION'),
        ('Live Action fight.mp4', 'LIVE_ACTION ACTION'),
        ('Gameplay.mp4', 'GAMEPLAY'),
        ('screen_record.mp4', 'SCREEN_RECORDING SCREEN_CAPTURE'),
        ('动画与真人.mp4', 'ANIMATION LIVE_ACTION'),
        ('/live/action.mp4', 'ACTION'),  # two path components, not a compound
        ('upstream_costume_subject.mp4', ''),
    ],
    'separators': [
        ('Live-Action.mp4', 'LIVE_ACTION'),
        ('LIVE_ACTION.mkv', 'LIVE_ACTION'),
        ('live.action fight.mp4', 'LIVE_ACTION ACTION'),
        ('Live  Action.mp4', 'LIVE_ACTION'),
        ('Screen Recording.mp4', 'SCREEN_RECORDING SCREEN_CAPTURE'),
        ('Screen-Recording.mp4', 'SCREEN_RECORDING SCREEN_CAPTURE'),
        ('screen_recording_01.mp4', 'SCREEN_RECORDING SCREEN_CAPTURE'),
        ('ScreenRecording.mp4', 'SCREEN_RECORDING SCREEN_CAPTURE'),
    ],
    'context': [
        ('无字幕_番剧.mp4', 'ANIMATION ANIME_SERIES'),
        ('非直播_教程.mp4', 'TUTORIAL'),
        ('cos 函数课程.mp4', 'TUTORIAL'),
        ('sub 命令教程.mp4', 'TUTORIAL'),
        ('/Anime/真人访谈.mp4', 'LIVE_ACTION'),  # folder name is misleading
        ('/Music/足球.mp4', 'SPORTS'),
        ('机甲战斗.mp4', 'SCI_FI ACTION'),
        ('Cosplay_旅行.mp4', 'LIVE_ACTION COSPLAY TRAVEL'),
    ],
}


def score(cases):
    exact = extra = missing = 0
    for path, truth in cases:
        result = classify(dict(name=path.split('/')[-1], path=path))
        actual = {label['id'] for label in result['labels']} - {'UNKNOWN'}
        expected = set(truth.split())
        exact += actual == expected
        extra += len(actual - expected)
        missing += len(expected - actual)
    return exact, extra, missing


# Fake per-frame responses, including weak true positives, weak false positives,
# a repeated error, a short decode and an empty decode. The JVM suite uses the same report.
ANIM = 'ANIMATED_FRAME'
HUD = 'GAME_HUD'
ART = 'ILLUSTRATION'
FRAMES = [
    ('clip01.mp4', [(ANIM, '纸伞'), (ANIM, '纸伞'), ()]),
    ('真人.mp4', [(ANIM, '夜景'), (), ()]),
    ('Gameplay.mp4', [(HUD,), (ART,), (ART,)]),
    ('动画与真人.mp4', [(ANIM,), (ANIM,), ()]),
    ('Live-Action.mp4', [(), (), ()]),
    ('动画.mp4', [(HUD, '小地图'), (HUD,), ()]),
    ('旅行.mp4', [(ART,)]),
    ('clip08.mp4', [(ART,), (), ()]),
    ('录屏.mp4', []),
]
FIXTURE = Path(__file__).resolve().parents[1] / 'app/src/test/resources/classification/quality-v1.json'


def videos():
    return [dict(mediaKey=f'test:{i}', name=name, path='/fixture/' + name, size=200, dateModified=100)
            for i, (name, _) in enumerate(FRAMES, 1)]


class SyntheticTagger:
    @staticmethod
    def tags(frame):
        return accepted_tags(dict(tags=list(frame[:1]), openTags=list(frame[1:])))


def report():
    work = [(i, classify(video)) for i, video in enumerate(videos())]
    rows = analyze(work, lambda i: FRAMES[i][1], SyntheticTagger(), caller_checks_digest=True)
    return dict(schemaVersion=1, classifierVersion=CLASSIFIER_VERSION, results=rows)


class ClassificationQualityTest(unittest.TestCase):
    def test_rule_diagnostics(self):
        for group, cases in RULE_CASES.items():
            result = score(cases)
            print(f'quality {group} (exact, extra, missing): {result}')
            if group != 'context':
                self.assertEqual(result, (len(cases), 0, 0), group)
        for case in RULE_CASES['context']:
            # Known false positives may disappear, but protect each correct label individually.
            limit = 0 if case[0] in ('机甲战斗.mp4', 'Cosplay_旅行.mp4') else 1
            with self.subTest(filename=case[0]):
                _, extra, missing = score([case])
                self.assertEqual(missing, 0)
                self.assertLessEqual(extra, limit)

    def test_compound_boundaries_preserve_identity_and_independent_action(self):
        for path, truth in (
            ('LiveAction.mp4', {'LIVE_ACTION'}),
            ('Live.-_Action_action.mp4', {'LIVE_ACTION', 'ACTION'}),
            ('/Live-Action/action.mp4', {'LIVE_ACTION', 'ACTION'}),
            ('Screen Record.mp4', {'SCREEN_RECORDING', 'SCREEN_CAPTURE'}),
            ('/Screen.Recording/动画.mp4', {'SCREEN_RECORDING', 'SCREEN_CAPTURE', 'ANIMATION'}),
            ('olive-action.mp4', {'ACTION'}),
            ('live-actions.mp4', {'UNKNOWN'}),
            ('sunscreen_recording.mp4', {'UNKNOWN'}),
            ('screen-recording2.mp4', {'UNKNOWN'}),
            ('/Screen/Recording.mp4', {'UNKNOWN'}),
            (r'live\action.mp4', {'ACTION'}),
        ):
            with self.subTest(path=path):
                name = path.split('/')[-1]
                row = classify(dict(name=name, folderPath=path, mediaKey='original'))
                self.assertEqual(truth, {label['id'] for label in row['labels']})
                self.assertEqual((name, path, 'original'), (row['name'], row['path'], row['mediaKey']))
        self.assertEqual('UNKNOWN', classify(dict(name='screen', path='recording'))['primaryLabel'])

    def test_visual_frame_consistency(self):
        def check(visual):
            row = dict(classify(videos()[0]), visualAnalysis=visual)
            return preview(videos(), dict(schemaVersion=1, results=[row]), require_labels=True)['counts']

        for visual in (
            {'status': 'ANALYZED', 'sampledFrames': 0, 'requestedFrames': 3, 'tags': []},
            {'status': 'ANALYZED', 'sampledFrames': 1, 'requestedFrames': 3},
            {'status': 'ANALYZED', 'sampledFrames': 4, 'requestedFrames': 3},
            {'status': 'ANALYZED', 'sampledFrames': -1},
            {'status': 'ANALYZED', 'requestedFrames': 0},
            {'status': 'ANALYZED', 'sampledFrames': True},
            {'status': 'ANALYZED', 'requestedFrames': '3'},
            {'status': 'ANALYZED', 'tags': [{'id': 'GAME_HUD', 'supportFrames': 2}], 'sampledFrames': 1},
            {'status': 'ANALYZED', 'openTags': [{'name': 'Lake', 'supportFrames': 2}], 'sampledFrames': 1},
            {'status': 'ANALYZED', 'tags': [{'id': 'GAME_HUD', 'supportFrames': 0}]},
            {'status': 'ANALYZED', 'tags': [{'id': 'GAME_HUD', 'supportFrames': 257}]},
            {'status': 'ANALYZED', 'tags': [{'id': 'GAME_HUD', 'supportFrames': None}]},
            {'status': 'ANALYZED', 'tags': [{'id': 'GAME_HUD', 'supportFrames': 1.0}]},
            {'status': 'NO_FRAMES', 'sampledFrames': 1},
            {'status': 'NO_FRAMES', 'tags': [{'id': 'GAME_HUD'}]},
            {'status': 'NO_FRAMES', 'openTags': [{'name': 'Lake', 'supportFrames': 1}]},
            {'status': 'LIMITED_SAMPLE', 'sampledFrames': 0},
            {'status': 'LIMITED_SAMPLE', 'sampledFrames': 3, 'requestedFrames': 3},
            {'status': 'LIMITED_SAMPLE', 'requestedFrames': 1},
            {'status': None, 'tags': [{'id': 'GAME_HUD'}], 'sampledFrames': 1, 'requestedFrames': 3},
        ):
            with self.subTest(visual=visual), self.assertRaises(ValueError):
                check(visual)
        for visual in ({'status': 'ANALYZED', 'tags': []},
                       {'sampledFrames': 1, 'requestedFrames': 1, 'status': 'ANALYZED', 'tags': []}):
            self.assertEqual(check(visual), {'MATCHED': 1})

    def test_desktop_report_matches_android_fixture(self):
        result = report()
        self.assertEqual(read_json(FIXTURE), result)
        self.assertEqual(preview(videos(), result, require_labels=True)['counts'],
                         {'MATCHED': 8, 'SKIPPED_NO_FRAMES': 1})
        rows = result['results']
        self.assertEqual(rows[1]['status'], 'AUTO')
        weak = {(i, tag['id']) for i, row in enumerate(rows, 1)
                for tag in row['visualAnalysis']['tags'] if tag['status'] == 'REVIEW'}
        self.assertEqual(weak, {(2, ANIM), (3, HUD), (7, ART), (8, ART)})
        self.assertEqual(rows[3]['status'], 'REVIEW')
        self.assertEqual(rows[6]['visualAnalysis']['status'], 'LIMITED_SAMPLE')
        self.assertEqual(rows[7]['visualAnalysis']['status'], 'ANALYZED')
