from io import BytesIO
from types import SimpleNamespace
import unittest

from tools.analyze_video_visuals import incremental
from tools.desktop_video_library import report_html
from tools.preview_video_classification_import import preview


class DesktopLibraryTest(unittest.TestCase):
    def test_html_escapes_untrusted_fields(self):
        result = report_html({'results': [{'name': '<img src=x onerror=alert(1)>',
            'labels': [{'id': '"><script>bad</script>'}]}]})
        self.assertNotIn('<img src=x', result)
        self.assertNotIn('<script>bad', result)
        self.assertIn('&lt;img', result)
        self.assertIn("default-src 'none'", result)

    def test_desktop_rows_cannot_match_android_inventory(self):
        current = {'name': 'clip.mp4', 'mediaKey': 'content://video/1', 'path': '/Movies/clip.mp4',
                   'size': 10, 'dateModified': 100}
        row = dict(current, mediaKey='desktop:clip.mp4', path='')
        self.assertEqual(preview([current], {'schemaVersion': 1, 'results': [row]})['counts'], {'UNMATCHED': 1})

    def test_rejects_video_changed_during_analysis(self):
        data = [b'original']
        path = SimpleNamespace(open=lambda _: BytesIO(data[0]))

        def analyze(work):
            data[0] = b'changed'
            return [row for _, row in work]

        with self.assertRaisesRegex(ValueError, 'changed during analysis'):
            incremental([(path, {'mediaKey': 'one'})], None, {'frames': 3}, analyze)

    def test_incremental_uses_bytes_and_model_config(self):
        base = {'mediaKey': 'one', 'path': '/Movies/a.mp4'}
        config = {'digest': 'model-a', 'frames': 3}
        calls = []

        def fake_analyzer(work):
            calls.append(len(work))
            return [dict(row, visualAnalysis={'status': 'ANALYZED', 'sampledFrames': 3,
                        'requestedFrames': 3, 'tags': [], 'openTags': []}) for _, row in work]

        def work(data):
            return [(SimpleNamespace(open=lambda _: BytesIO(data)), base)]

        initial = incremental(work(b'ab'), None, config, fake_analyzer)
        prior = dict(incrementalConfig=config, results=initial)
        self.assertEqual(incremental(work(b'ab'), prior, config, fake_analyzer), initial)
        incremental(work(b'ba'), prior, config, fake_analyzer)
        incremental(work(b'ab'), prior, {'digest': 'model-b', 'frames': 3}, fake_analyzer)
        self.assertEqual(calls, [1, 1, 1])  # Reused rows no longer invoke the analyzer at all.


if __name__ == '__main__':
    unittest.main()
