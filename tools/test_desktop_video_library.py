from contextlib import redirect_stderr
from html import unescape
from io import BytesIO, StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from tools.analyze_video_visuals import incremental
from tools.desktop_video_library import main, report_data, report_html
from tools.preview_video_classification_import import preview


class DesktopLibraryTest(unittest.TestCase):
    @staticmethod
    def payload(html):
        return json.loads(unescape(html.split('<div id="data" hidden>', 1)[1].split('</div>', 1)[0]))

    def test_self_contained_text_round_trip_and_private_fields_omitted(self):
        name = '</div><script>bad()</script>&lt;img&gt;"\'\n\u2028.mp4'
        row = dict(name=name, path='/private/' + name, mediaKey='private-key', labels=[],
                   status='已导入', visualAnalysis=dict(tags=[dict(id='BEACH', displayName='已导入')],
                                                     openTags=[dict(name='<img>', supportFrames=1)]))
        html = report_html(dict(schemaVersion=1, results=[row]))
        self.assertEqual(html.count('<script>'), 1)
        for text in ('<script>bad', 'private-key', '/private/', '已导入', 'innerHTML', 'src='):
            self.assertNotIn(text, html)
        data = self.payload(html)
        self.assertEqual(data['rows'], [[name, '', 'desktop', [0]]])
        self.assertEqual(data['labels'], ['海边'])

    def test_open_names_normalize_once_and_keep_namespaces(self):
        def row(*names):
            return dict(labels=[dict(id='BEACH')], visualAnalysis=dict(
                tags=[dict(id='ILLUSTRATION')],
                openTags=[dict(name=n, supportFrames=1) for n in names]))
        data = report_data(dict(schemaVersion=1, results=[
            row('　Ｓｋｙ  ', 'sky', 'Beach', '插画', '蓝　 天', 'bad\u202e'),
            row('SKY', '蓝 天', 'Straße', 'STRASSE')]))
        self.assertTrue(data['validReport'])
        self.assertEqual(data['labels'], ['海边', '插画', 'Sky（候选）', 'Beach（候选）',
                                          '插画（候选）', '蓝 天（候选）', 'Straße（候选）', 'STRASSE（候选）'])
        self.assertEqual([r[3] for r in data['rows']], [[0, 1, 2, 3, 4, 5], [0, 1, 2, 5, 6, 7]])

    def test_no_frames_excludes_rule_and_person_filters_but_preserves_diagnostics(self):
        base = dict(name='a.mp4', path='/a.mp4', size=5, dateModified=20, labels=[])
        failed = dict(base, name='b.mp4', path='/b.mp4', labels=[dict(id='HD')],
                      personGroupCandidates=['face-group-0001'],
                      visualAnalysis=dict(status='NO_FRAMES', sampledFrames=0))
        for scope in (dict(reportId='a' * 32), dict(personGrouping=dict(scope='a' * 32))):
            report = dict(schemaVersion=1, results=[
                dict(base, personGroupCandidates=['face-group-0002']), failed,
                dict(base, path='', status='REVIEW'), dict(base, path='', status='NO_FRAMES')], **scope)
            data = self.payload(report_html(report))
            self.assertTrue(data['validReport'])
            self.assertEqual(data['labels'], ['face-group-0002'])
            self.assertEqual(data['rows'], [['a.mp4', '', 'candidate', [0]],
                                            ['b.mp4', 'NO_FRAMES', 'skipped', []],
                                            ['a.mp4', 'REVIEW', 'desktop', []],
                                            ['a.mp4', '', 'desktop', []]])

    def test_duplicate_source_precedes_skip_but_never_restores_failed_tags(self):
        row = dict(name='a', path='/a', size=1, dateModified=1, mediaKey='key', labels=[])
        failed = dict(row, visualAnalysis=dict(status='NO_FRAMES'), labels=[dict(id='HD')])
        data = report_data(dict(schemaVersion=1, results=[row, failed]))
        self.assertEqual(data['labels'], [])
        self.assertEqual(data['rows'], [('a', '', 'duplicate', []), ('a', 'NO_FRAMES', 'duplicate', [])])

    def test_legacy_or_invalid_report_never_claims_phone_candidates(self):
        row = dict(name='a', path='/a', size=1, dateModified=1, labels=[dict(id='ANIMATION')])
        for report in (dict(results=[row]), dict(schemaVersion=1, results=[row, dict(row, size=-1)])):
            data = report_data(report)
            self.assertFalse(data['validReport'])
            self.assertTrue(all(r[2] == 'desktop' for r in data['rows']))
            self.assertEqual(data['labels'], ['ANIMATION'])

    def test_empty_and_maximum_rows_do_not_prebuild_cards_or_checkboxes(self):
        for count in (0, 50_000):
            html = report_html(dict(schemaVersion=1, results=[dict(name='clip', labels=[dict(id='HD')])] * count))
            self.assertEqual(len(self.payload(html)['rows']), count)
            self.assertNotIn('<li', html)
            self.assertNotIn('type="checkbox"', html)

    def test_rejects_malformed_containers_and_overlong_fields(self):
        for rows in ([{}] * 50_001, [1], [dict(name='😀' * 513)], [dict(name='\ud800')],
                     [dict(labels=[42])], [dict(visualAnalysis=[])], [dict(visualAnalysis=dict(openTags=[{}] * 9))],
                     [dict(visualAnalysis=dict(openTags=[dict(name='a' * 257)]))],
                     [dict(personGroupCandidates=['x'] * 65)], [dict(extra='x' * 16385)]):
            with self.assertRaises(ValueError):
                report_html(dict(results=rows))

    def test_cli_rejects_duplicate_json_and_preserves_existing_output(self):
        with TemporaryDirectory() as temp, redirect_stderr(StringIO()):
            src, out = Path(temp) / 'report.json', Path(temp) / 'local.html'
            with patch('sys.argv', ['desktop_video_library', 'report', str(src), str(out)]):
                src.write_text('{"results":[],"results":[]}', encoding='utf-8')
                with self.assertRaises(SystemExit):
                    main()
                self.assertFalse(out.exists())
                src.write_text('{"results":[]}', encoding='utf-8')
                main()
                original = out.read_bytes()
                src.write_text('{"results":[{}]}', encoding='utf-8')
                with self.assertRaises(SystemExit):
                    main()
                self.assertEqual(out.read_bytes(), original)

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
