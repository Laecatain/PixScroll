from pathlib import Path
from unittest import TestCase, main
from unittest.mock import patch

from tempfile import TemporaryDirectory
from tools.associate_video_copies import associate, desktop_digest, quick_digest, scan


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
        with patch('tools.associate_video_copies.desktop_digest', return_value='b' * 64):
            out, _ = associate(self.manifest, self.root, files, {0: 'clip.mp4'})
        self.assertEqual(out['videos'], [{**self.row, 'desktopFile': 'clip.mp4', 'desktopSha256': 'b' * 64}])

    def test_verified_renamed_copy(self):
        self.row['sha256'] = 'a' * 64
        with patch('tools.associate_video_copies.desktop_digest', return_value='a' * 64):
            out, report = associate(self.manifest, self.root, [('renamed.mp4', 8)], {})
        self.assertEqual(out['videos'][0]['desktopFile'], 'renamed.mp4')
        self.assertEqual(report['records'][0]['status'], 'VERIFIED')

    def test_shared_vector_prefilter_collision_and_batch_cache(self):
        data = bytearray(i % 251 for i in range(262147))
        self.row.update(size=len(data), sha256='565346d25af8756a9580806aa24147ae08410e75128c3a56564fa8a333300b0b',
                        quickSha256='648496ffea7464522f1ba0aae7a90f73a830ee65d7446a50c206eb5cf48b4d9f')
        with TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            copy = root / 'renamed.mp4'
            copy.write_bytes(data)
            self.assertEqual(desktop_digest(copy), self.row['sha256'])
            self.assertEqual(quick_digest(copy, len(data)), self.row['quickSha256'])
            data[70000] ^= 1  # Outside the three windows.
            (root / 'collision.mp4').write_bytes(data)
            data[0] ^= 1
            (root / 'reject.mp4').write_bytes(data)
            files = scan(root)
            out, _ = associate(self.manifest, root, files, {})
            self.assertEqual(out['videos'], [{**self.row, 'desktopFile': copy.name, 'desktopSha256': desktop_digest(copy)}])
            self.manifest['videos'].append({**self.row, 'mediaKey': 'other', 'path': '/Other/clip.mp4'})
            with patch('tools.associate_video_copies.quick_digest', wraps=quick_digest) as quick, \
                    patch('tools.associate_video_copies.desktop_digest', wraps=desktop_digest) as full:
                out, report = associate(self.manifest, root, files, {})
                self.assertEqual(quick.call_count, 3)
                self.assertEqual(full.call_count, 2)
                self.assertEqual([r['status'] for r in report['records']], ['CONFLICT', 'CONFLICT'])
                self.assertFalse(out['videos'])

    def test_quick_only_renamed_needs_approval_even_at_small_file_boundary(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            copy = root / 'renamed.mp4'
            copy.write_bytes(bytes(196608))
            self.row.update(size=196608, quickSha256=desktop_digest(copy))
            files = scan(root)
            out, report = associate(self.manifest, root, files, {})
            self.assertFalse(out['videos'])
            self.assertEqual(report['records'][0]['status'], 'REVIEW')
            out, _ = associate(self.manifest, root, files, {0: copy.name})
            self.assertEqual(out['videos'], [{**self.row, 'desktopFile': copy.name, 'desktopSha256': desktop_digest(copy)}])
            self.row['sha256'] = self.row['quickSha256']
            with patch('tools.associate_video_copies.desktop_digest', wraps=desktop_digest) as full:
                out, _ = associate(self.manifest, root, files, {})
                self.assertEqual(full.call_count, 1)
                self.assertTrue(out['videos'])
            self.row['quickSha256'] = 'invalid'
            with self.assertRaises(ValueError):
                associate(self.manifest, root, files, {})

    def test_multiple_identical_copies_require_manual_selection(self):
        self.row['sha256'] = 'a' * 64
        files = [('renamed.mp4', 8), ('clip.mp4', 8)]
        with patch('tools.associate_video_copies.desktop_digest', return_value='a' * 64):
            out, report = associate(self.manifest, self.root, files, {})
            self.assertFalse(out['videos'])
            self.assertEqual(report['records'][0]['status'], 'REVIEW')

    def test_duplicate_claims_and_invalid_approval(self):
        self.manifest['videos'].append({**self.row, 'path': '/Other/clip.mp4', 'mediaKey': 'other'})
        out, report = associate(self.manifest, self.root, [('clip.mp4', 8)], {0: 'clip.mp4', 1: 'clip.mp4'})
        self.assertFalse(out['videos'])
        self.assertEqual([row['status'] for row in report['records']], ['CONFLICT', 'CONFLICT'])
        with self.assertRaises(ValueError):
            associate(self.manifest, self.root, [('clip.mp4', 8)], {0: '../elsewhere.mp4'})


if __name__ == '__main__':
    main()
