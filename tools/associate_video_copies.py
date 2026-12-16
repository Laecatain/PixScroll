"""Suggest desktop copies for a phone inventory; weak matches require explicit approval."""
import argparse
from hashlib import sha256
from collections import defaultdict, Counter
import json
from pathlib import Path

from .analyze_video_visuals import VIDEO_SUFFIXES, desktop_digest, plan
from .video_manifest_io import MAX_JSON_BYTES, MAX_VIDEO_ROWS, digest_field, media_key, read_json, validate_rows


BLOCK = 65536


def quick_digest(path, size):
    if size <= 3 * BLOCK:
        return desktop_digest(path)
    digest = sha256()
    with path.open('rb') as stream:
        for offset in (0, (size - BLOCK) // 2, size - BLOCK):
            stream.seek(offset)
            data = stream.read(BLOCK)
            if len(data) != BLOCK:
                raise ValueError('Desktop copy changed during fingerprinting')
            digest.update(data)
    return digest.hexdigest()


def verify_linked(paths, root):
    """Explicitly audit a set of trusted linked manifests without maintaining a ledger."""
    files, keys, stamps = set(), set(), set()
    total = 0
    for path in paths:
        manifest = read_json(path)
        if (not isinstance(manifest, dict) or type(manifest.get('schemaVersion')) is not int
                or manifest['schemaVersion'] != 1 or manifest.get('scope') == 'desktop-only'):
            raise ValueError('Expected v1 linked inventories')
        videos = manifest.get('videos')
        validate_rows(videos, 'videos', limit=MAX_VIDEO_ROWS - total)
        if not videos:
            raise ValueError('Empty linked inventory')
        for start in range(0, len(videos), 50):
            for _, row in plan(videos[start:start + 50], root, claimed_files=files):
                stamp = (row['path'], row['size'], row['dateModified'])
                key = row['mediaKey']
                if not key or not stamp[0] or not stamp[1] or not stamp[2] or not row.get('_expectedDesktopSha256'):
                    raise ValueError('Require linked rows with a media key, path, size, time and SHA-256 binding')
                if key in keys or stamp in stamps:
                    raise ValueError('Duplicate phone identity across linked inventories')
                keys.add(key)
                stamps.add(stamp)
                total += 1
    return total


def scan(root):
    files = []
    # Deliberately non-recursive, matching the desktop directory inventory.
    for path in sorted(root.iterdir()):
        if path.name.startswith('.') or path.is_symlink() or path.suffix.lower() not in VIDEO_SUFFIXES or not path.is_file():
            continue
        if path.resolve().parent == root:
            files.append((path.name, path.stat().st_size))
    return files


def associate(manifest, root, files, approvals, *, batch=1):
    if not isinstance(manifest, dict) or type(manifest.get('schemaVersion')) is not int or manifest['schemaVersion'] != 1 or manifest.get('scope') == 'desktop-only':
        raise ValueError('Expected a schema v1 phone inventory')
    videos = manifest.get('videos')
    validate_rows(videos, 'videos')
    if batch < 1 or (batch > 1 and (batch - 1) * 50 >= len(videos)):
        raise ValueError('Invalid batch number')
    selected = range((batch - 1) * 50, min(batch * 50, len(videos)))
    if set(approvals) - set(selected):
        raise ValueError('Approval refers to a row outside this batch')
    by_size, by_name_size = defaultdict(list), defaultdict(list)
    for name, size in files:
        by_size[size].append(name)
        by_name_size[(name.casefold(), size)].append(name)
    hashes, quick_hashes = {}, {}
    report, linked = [], []
    # Index all phone claims, but hash only files considered for this batch. Across
    # batches even a possible weak second claimant must not be silently approved.
    other_full, other_quick, other_names = set(), set(), set()
    keys, stamps = Counter(), Counter()
    for index, row in enumerate(videos):
        if not isinstance(row, dict):
            raise ValueError(f'videos[{index}] must be an object')
        name, path, size = row.get('name'), row.get('path'), row.get('size')
        if not isinstance(name, str) or not name or not isinstance(path, str) or not path.startswith('/') or path.rsplit('/', 1)[-1] != name or type(size) is not int or size <= 0:
            raise ValueError(f'videos[{index}] lacks a verifiable phone path and size')
        if 'desktopSha256' in row or 'phoneSha256' in row or 'desktopFile' in row:
            raise ValueError('Use an original phone manifest, not a previously linked file')
        key = media_key(row)
        if key:
            keys[key] += 1
        if type(row.get('dateModified', 0)) is not int:
            raise ValueError(f'videos[{index}] has invalid dateModified')
        stamps[(path, size, row.get('dateModified'))] += 1
        digest = digest_field(row, 'sha256')
        quick = digest_field(row, 'quickSha256')
        if index not in selected:
            if digest:
                other_full.add((size, digest))
            elif quick:
                other_quick.add((size, quick))
            else:
                other_names.add((size, name.casefold()))
            continue
        if digest or quick:
            candidates = []
            for local in by_size[size]:
                if quick:
                    # For small files both digests cover exactly the same bytes.
                    cache = hashes if size <= 3 * BLOCK else quick_hashes
                    if local not in cache:
                        cache[local] = quick_digest(root / local, size)
                    if cache[local] != quick:
                        continue
                if digest:
                    if local not in hashes:
                        hashes[local] = desktop_digest(root / local)
                    if hashes[local] != digest:
                        continue
                candidates.append(local)
        else:
            candidates = by_name_size[(name.casefold(), size)]
        approved = approvals.get(index)
        if approved is not None and approved not in candidates:
            raise ValueError(f'videos[{index}] approval must select one of its current candidates')
        chosen = approved if approved is not None else candidates[0] if digest and len(candidates) == 1 else None
        status = ('APPROVED' if approved is not None else 'VERIFIED') if chosen else ('REVIEW' if candidates else 'UNMATCHED')
        report.append(dict(row=index, name=name, status=status, candidates=candidates, desktopFile=chosen))
        linked.append((row, chosen))
    duplicate = Counter(file for _, file in linked if file is not None)
    output = []
    for item, (row, chosen) in zip(report, linked):
        if not chosen:
            continue
        size = row['size']
        if (duplicate[chosen] > 1 or keys[media_key(row)] > 1 or
                stamps[(row['path'], size, row.get('dateModified'))] > 1):
            item.update(status='CONFLICT', desktopFile=None)
            continue
        if chosen not in hashes:
            hashes[chosen] = desktop_digest(root / chosen)
        bound = hashes[chosen]
        if other_quick and chosen not in quick_hashes:
            quick_hashes[chosen] = bound if size <= 3 * BLOCK else quick_digest(root / chosen, size)
        if ((size, bound) in other_full or (size, quick_hashes.get(chosen)) in other_quick or
                (size, chosen.casefold()) in other_names):
            item.update(status='CONFLICT', desktopFile=None)
            continue
        output.append({**row, 'desktopFile': chosen, 'desktopSha256': bound})
    return dict(schemaVersion=1, videos=output), dict(batch=batch, records=report)


def write_new(path, document):
    data = (json.dumps(document, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
    if len(data) > MAX_JSON_BYTES:
        raise ValueError('Output exceeds 32 MiB')
    with path.open('xb') as stream:
        stream.write(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('inventory', type=Path)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--batch', type=int, default=1)
    parser.add_argument('--verify-linked', type=Path, nargs='+', metavar='OTHER',
                        help='Check the first linked inventory and other linked inventories together, read only')
    parser.add_argument('--accept', action='append', default=[], metavar='ROW=FILE')
    parser.add_argument('--output', type=Path, help='Write confirmed rows to a new visual-analysis inventory')
    args = parser.parse_args()
    try:
        root = args.directory.resolve(strict=True)
        if args.verify_linked:
            if args.accept or args.output or args.batch != 1:
                raise ValueError('Linked verification is read only and cannot select a batch')
            total = verify_linked([args.inventory, *args.verify_linked], root)
            print(json.dumps({'verifiedClaims': total}))
            return
        approvals = {}
        for entry in args.accept:
            row, sep, file = entry.partition('=')
            if not sep or not row.isascii() or not row.isdecimal() or int(row) in approvals:
                raise ValueError('Use --accept ROW=FILE once per approved row')
            approvals[int(row)] = file
        if approvals and args.output is None:
            raise ValueError('Explicit approvals require --output')
        result, report = associate(read_json(args.inventory), root, scan(root), approvals, batch=args.batch)
        if args.output:
            if not result['videos']:
                raise ValueError('No verified or explicitly approved videos to write')
            write_new(args.output, result)
        print(json.dumps(report, ensure_ascii=True, indent=2))
    except (OSError, ValueError, RuntimeError) as exc:
        parser.exit(2, f'Association failed: {exc}\n')


if __name__ == '__main__':
    main()
