from pathlib import Path
from unittest import TestCase, main
from unittest.mock import patch

from tools.associate_video_copies import associate


class AssociateTest(TestCase):
    def setUp(self):
        self.row = {'name': 'clip.mp4', 'path': '/Movies/clip.mp4', 'size': 8, 'dateModified': 100, 'mediaKey': 'phone'}
        self.manifest = {'schemaVersion': 1, 'videos': [self.row]}
        self.root = Path('.')

    def test_same_name_and_size_never_auto_links(self):
        files = [('clip.mp4', 8)]
        out, preview = associate(self.manifest, self.root, files, {})
        self.assertEqual(out['videos'], [])
        self.assertEqual(preview['records'][0]['status'], 'REVIEW')
        out, _ = associate(self.manifest, self.root, files, {0: 'clip.mp4'})
        self.assertEqual(out['videos'], [{**self.row, 'desktopFile': 'clip.mp4'}])

    def test_verified_renamed_copy(self):
        self.row['sha256'] = 'a' * 64
        with patch('tools.associate_video_copies.desktop_digest', return_value='a' * 64):
            out, report = associate(self.manifest, self.root, [('renamed.mp4', 8)], {})
        self.assertEqual(out['videos'][0]['desktopFile'], 'renamed.mp4')
        self.assertEqual(report['records'][0]['status'], 'VERIFIED')

    def test_duplicate_claims_and_invalid_approval(self):
        self.manifest['videos'].append({**self.row, 'path': '/Other/clip.mp4', 'mediaKey': 'other'})
        out, report = associate(self.manifest, self.root, [('clip.mp4', 8)], {0: 'clip.mp4', 1: 'clip.mp4'})
        self.assertFalse(out['videos'])
        self.assertEqual([row['status'] for row in report['records']], ['CONFLICT', 'CONFLICT'])
        with self.assertRaises(ValueError):
            associate(self.manifest, self.root, [('clip.mp4', 8)], {0: '../elsewhere.mp4'})


if __name__ == '__main__':
    main()
