"""The Android JVM suite imports this same synthetic desktop report."""
from pathlib import Path
from unittest import TestCase

from tools.preview_video_classification_import import preview
from tools.video_manifest_io import read_json


class ClassificationInteropTest(TestCase):
    def test_shared_android_import_report(self):
        fixture = Path(__file__).resolve().parents[1] / 'app/src/test/resources/classification/interop-v1.json'
        videos = [dict(mediaKey=f'content://media/{i}', name=f'clip{i}.mp4',
                       path=f'/Movies/clip{i}.mp4', size=200, dateModified=100)
                  for i in range(1, 5)]
        result = preview(videos, read_json(fixture), require_labels=True)
        bound = read_json(fixture.with_name('interop-digest-v1.json'))
        videos[0]['sha256'] = 'ab' * 32
        self.assertEqual({'MATCHED': 1}, preview(videos, bound, require_labels=True)['counts'])
        videos[0]['sha256'] = 'cd' * 32
        self.assertEqual({'DIGEST_MISMATCH': 1}, preview(videos, bound, require_labels=True)['counts'])
        self.assertEqual(['MATCHED', 'SKIPPED_NO_FRAMES', 'DUPLICATE_RESULT', 'DUPLICATE_RESULT'],
                         [row['status'] for row in result['records']])
