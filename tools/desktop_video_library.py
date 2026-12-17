"""Generate a desktop-only inventory or a self-contained local filter report."""
import argparse
from html import escape
import json
from pathlib import Path

from .analyze_video_visuals import VIDEO_SUFFIXES
from .preview_video_classification_import import FIXED_LABEL_IDS, preview_and_count, report_objects, signature
from .video_manifest_io import MAX_JSON_OBJECTS, MAX_VIDEO_ROWS, read_json, validate_rows
from .visual_video_tags import TAGS, normalize_open_label


def inventory(root):
    rows = []
    for path in sorted(root.iterdir()):
        if path.name.startswith('.') or path.is_symlink() or path.suffix.lower() not in VIDEO_SUFFIXES or not path.is_file():
            continue
        if path.resolve().parent != root:
            continue
        stat = path.stat()
        rows.append(dict(name=path.name, mediaKey='desktop:' + path.name, desktopFile=path.name,
                         size=stat.st_size, dateModified=int(stat.st_mtime)))
    return dict(schemaVersion=1, scope='desktop-only', videos=rows)


def _text(value, field, limit=16384):
    if not isinstance(value, str) or len(value.encode('utf-16-le')) > 2 * limit:
        raise ValueError(f'invalid {field}')
    return value


def _objects(items, field, limit):
    validate_rows(items, field, limit=limit)
    if not all(isinstance(item, dict) for item in items):
        raise ValueError(f'expected objects in {field}')
    return items


def _labels(row, visual, scoped):
    # Keep the three namespaces distinct even for legacy or hand-written reports.
    for source, field in ((row, 'labels'), (visual, 'tags')):
        for tag in _objects(source.get(field, []), field, len(FIXED_LABEL_IDS)):
            key = _text(tag.get('id'), field + '.id', 64)
            yield ('fixed', key), TAGS.get(key, key)
    for tag in _objects(visual.get('openTags', []), 'openTags', 8):
        name = normalize_open_label(_text(tag.get('name'), 'openTags.name', 256))
        if name:
            yield ('open', name.lower()), name + '（候选）'
    groups = row.get('personGroupCandidates', [])
    validate_rows(groups, 'personGroupCandidates', limit=64)
    if scoped:
        for group in groups:
            yield ('person', _text(group, 'person group', 32)), group


def report_data(report):
    if not isinstance(report, dict):
        raise ValueError('expected a report object')
    rows = _objects(report.get('results'), 'results', MAX_VIDEO_ROWS)
    # With no inventory, preview can still validate v1 and detect repeated source
    # keys (including skipped rows). It cannot establish any phone matches.
    try:
        checks, objects = preview_and_count([], report, require_labels=True)
    except ValueError:
        # Desktop-only reports can lack an Android envelope or matching fields.
        checks, objects = None, report_objects(report)
    if objects > MAX_JSON_OBJECTS:
        raise ValueError('too many JSON objects')
    grouping = report.get('personGrouping', {})
    if not isinstance(grouping, dict):
        raise ValueError('expected a personGrouping object')
    scoped = bool(grouping.get('scope') or report.get('reportId'))
    labels, ids, cards = [], {}, []
    for i, row in enumerate(rows):
        visual = row.get('visualAnalysis', {})
        if not isinstance(visual, dict):
            raise ValueError('expected a visualAnalysis object')
        name = _text(row.get('name', ''), 'name', 1024)
        status = visual.get('status')
        no_frames = status == 'NO_FRAMES'
        if status is None:
            status = row.get('status')
            status = status if status in ('AUTO', 'REVIEW') else ''
        elif status not in ('ANALYZED', 'LIMITED_SAMPLE', 'NO_FRAMES'):
            status = '未知画面分析状态'
        if checks and checks['records'][i]['status'] == 'DUPLICATE_RESULT':
            kind = 'duplicate'
        elif no_frames:
            kind = 'skipped'
        elif checks and signature(row):
            kind = 'candidate'
        else:
            kind = 'desktop'
        if no_frames:
            cards.append((name, status, kind, []))
            continue
        own = {}
        for key, title in _labels(row, visual, scoped):
            if key not in ids:
                ids[key] = len(labels)
                labels.append(title)
            own[ids[key]] = None
        cards.append((name, status, kind, list(own)))
    return dict(rows=cards, labels=labels, validReport=checks is not None)


def report_html(report):
    # Insert JSON once as escaped HTML text, never into script or attributes.
    data = json.dumps(report_data(report), ensure_ascii=False, separators=(',', ':'))
    template = Path(__file__).with_name('desktop_video_report.html').read_text(encoding='utf-8')
    return template.replace('<!--REPORT_DATA-->', escape(data, quote=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('inventory', 'report'))
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--batch', type=int, default=1, help='1-based inventory batch of at most 50 videos')
    args = parser.parse_args()
    try:
        if args.mode == 'inventory':
            if args.batch < 1:
                raise ValueError('batch must be positive')
            data = inventory(args.source.resolve(strict=True))
            first = (args.batch - 1) * 50
            if first >= len(data['videos']) and args.batch != 1:
                raise ValueError('batch is beyond the end of the directory')
            data['videos'] = data['videos'][first:first + 50]
            result = json.dumps(data, ensure_ascii=False, indent=2)
        else:
            result = report_html(read_json(args.source))
        with args.output.open('x', encoding='utf-8') as out:
            out.write(result + '\n')
    except (OSError, ValueError, TypeError, AttributeError, KeyError) as exc:
        parser.exit(2, f'Desktop library failed: {exc}\n')


if __name__ == '__main__':
    main()
