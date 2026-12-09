"""Generate a desktop-only inventory or a self-contained local filter report."""
import argparse
from html import escape
import json
from pathlib import Path

from .analyze_video_visuals import VIDEO_SUFFIXES
from .video_manifest_io import read_json, validate_rows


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


def report_html(report):
    rows = report.get('results')
    validate_rows(rows, 'results', limit=2000)
    cards, choices = [], set()
    scope = (report.get('personGrouping') or {}).get('scope')
    for row in rows:
        visual = row.get('visualAnalysis') or {}
        labels = {str(tag['id']): str(tag['id']) for tag in (row.get('labels') or []) if tag.get('id')}
        for tag in visual.get('tags', []):
            labels[str(tag['id'])] = str(tag.get('displayName') or tag['id'])
        for tag in visual.get('openTags', []):
            if isinstance(tag, dict) and isinstance(tag.get('name'), str):
                name = tag['name']
                labels['open:' + name.lower()] = name + '（候选）'
        if scope:
            labels.update({f'person:{scope}:{group}': str(group) for group in row.get('personGroupCandidates', [])})
        choices.update(labels.items())
        data = escape(json.dumps(list(labels), ensure_ascii=False), quote=True)
        title = escape(str(row.get('name', '')))
        detail = escape(' · '.join(labels.values()))
        status = escape(str(visual.get('status', row.get('status', ''))))
        cards.append(f'<li data-tags="{data}"><strong>{title}</strong><br>{detail}<br><small>{status}</small></li>')
    options = ''.join(f'<label><input type="checkbox" value="{escape(key, quote=True)}">{escape(label)}</label> '
                      for key, label in sorted(choices))
    return '''<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'">
<title>PixScroll 本地分类报告</title><style>body{font:16px system-ui;max-width:65rem;margin:2rem auto;padding:1rem}li{margin-block:1rem}label{display:inline-block}</style>
<h1>PixScroll 本地分类报告</h1><p>包含私人文件名及人物关联，请勿分享。多个标签同时满足才显示。</p>
<input id="query" placeholder="搜索文件名"> <output id="count"></output><p>''' + options + '</p><ul>' + ''.join(cards) + '''</ul>
<script>
const cards = [...document.querySelectorAll('li')];
function filter() {
 const q = document.getElementById('query').value.trim().toLowerCase();
 const tags = [...document.querySelectorAll('input:checked')].map(x => x.value);
 let count = 0;
 for (const card of cards) {
  const own = JSON.parse(card.dataset.tags);
  card.hidden = !card.querySelector('strong').textContent.toLowerCase().includes(q) || !tags.every(t => own.includes(t));
  if (!card.hidden) count++;
 }
 document.getElementById('count').textContent = count + ' 个视频';
}
document.addEventListener('input', filter); filter();
</script></html>'''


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
