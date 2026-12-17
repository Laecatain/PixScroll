#!/usr/bin/env python3
"""Dry-run matching of classification results against a fresh video manifest."""
from __future__ import annotations

import argparse
import json
import re
from uuid import UUID
from collections import Counter
from pathlib import Path

if __package__:
    from .video_manifest_io import MAX_VIDEO_ROWS, digest_field, media_key as identity, read_json, validate_rows
else:
    from video_manifest_io import MAX_VIDEO_ROWS, digest_field, media_key as identity, read_json, validate_rows


# Android ClassificationLabel includes legacy fixed visual IDs as well as current outputs.
FIXED_LABEL_IDS = frozenset("""
    ANIMATION LIVE_ACTION GAMEPLAY CGI_3D SCREEN_RECORDING STREAM_CLIP MUSIC_VIDEO
    ANIME_SERIES ANIME_MOVIE MAD_AMV OP_ED_PV VTUBER COSPLAY SUBTITLED ACTION FANTASY
    SCI_FI TRAVEL TUTORIAL PERFORMANCE SPORTS CAMERA DOWNLOAD MESSAGING_APP BILIBILI
    YOUTUBE SCREEN_CAPTURE VERTICAL HORIZONTAL HD LARGE_FILE UNKNOWN WHITE_HAIR CAT_EARS
    ARMOR STAGE_COSTUME SCHOOL_UNIFORM MASK MECHA STAGE DANCE OUTDOOR BEACH SNOW CITY_NIGHT
    ANIMATED_FRAME GAME_HUD ILLUSTRATION
""".split())


def _check_label(value, field):
    if not isinstance(value, str) or value not in FIXED_LABEL_IDS:
        raise ValueError(f"invalid fixed label ID at {field}")


def _check_labels(labels, field):
    validate_rows(labels, field, limit=len(FIXED_LABEL_IDS))
    seen = set()
    for i, label in enumerate(labels):
        value = label.get("id") if isinstance(label, dict) else None
        _check_label(value, f"{field}[{i}].id")
        if value in seen:
            raise ValueError(f"duplicate fixed label ID at {field}[{i}]")
        seen.add(value)


def _scope(value):
    if not isinstance(value, str) or not re.fullmatch(
            r'[a-fA-F0-9]{32}|[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}', value):
        raise ValueError('invalid report UUID')
    return UUID(value)


def _person_scope(result):
    scope = _scope(result['reportId']) if 'reportId' in result else None
    if 'personGrouping' in result:
        grouping = result['personGrouping']
        if not isinstance(grouping, dict):
            raise ValueError('expected personGrouping object')
        declared = _scope(grouping.get('scope'))
        if scope and declared != scope:
            raise ValueError('conflicting report UUIDs')
        scope = declared
    return scope


def _bounded_string(value, limit):
    return (isinstance(value, str) and len(value) <= limit
            and (value.isascii() or len(value.encode('utf-16-le')) <= 2 * limit))


def report_objects(value, depth=0):
    """Count objects while enforcing Android's container and string limits, even in skipped fields."""
    if isinstance(value, dict):
        if depth >= 24 or len(value) > 128:
            raise ValueError('Object exceeds Android JSON depth or member limit')
        count = 1
        for key, child in value.items():
            if not _bounded_string(key, 16384):
                raise ValueError('Key exceeds Android JSON string limit')
            count += report_objects(child, depth + 1)
        return count
    if isinstance(value, list):
        if depth >= 24 or len(value) > MAX_VIDEO_ROWS:
            raise ValueError('Array exceeds Android JSON depth or length limit')
        return sum(report_objects(child, depth + 1) for child in value)
    if isinstance(value, str) and not _bounded_string(value, 16384):
        raise ValueError('String exceeds Android JSON limit')
    return 0


def _check_frames(visual, field):
    # Match Android's replacement rules, including status-less legacy evidence.
    for key, lower in (('requestedFrames', 1), ('sampledFrames', 0)):
        if key in visual and (type(visual[key]) is not int or not lower <= visual[key] < 2**63):
            raise ValueError(f'invalid {field}.{key}')
    minimum = 0
    for tag in visual.get('tags', []) + visual.get('openTags', []):
        support = tag.get('supportFrames', 1)
        if type(support) is not int or not 1 <= support <= 256:
            raise ValueError(f'invalid {field} tag supportFrames')
        minimum = max(minimum, support)
    status = visual.get('status')
    target = visual.get('requestedFrames')
    count = visual.get('sampledFrames')
    if target is not None and (target < minimum or (status == 'LIMITED_SAMPLE' and target <= max(1, minimum))):
        raise ValueError(f'inconsistent {field}.requestedFrames')
    if status == 'NO_FRAMES' and minimum:
        raise ValueError(f'unexpected {field} tags without frames')
    if count is None:
        return
    if count < minimum or (target is not None and count > target):
        raise ValueError(f'inconsistent {field}.sampledFrames')
    if status == 'NO_FRAMES':
        valid = count == 0
    elif status == 'LIMITED_SAMPLE':
        valid = count > 0 and (target is None or count < target)
    elif status == 'ANALYZED' or (status is None and minimum):
        valid = count > 0 and (target is None or count == target)
    else:
        return
    if not valid:
        raise ValueError(f'inconsistent {field} status and frame counts')


def _validate_record(record, index, scope):
    field = f"results[{index}]"
    # Legacy identity-only previews omit labels. Validate every supplied fixed label,
    # keeping the two arrays independent as Android unions them after validation.
    if "labels" in record:
        _check_labels(record["labels"], f"{field}.labels")
    if "primaryLabel" in record:
        _check_label(record["primaryLabel"], f"{field}.primaryLabel")
    visual = record.get("visualAnalysis", {})
    if not isinstance(visual, dict):
        raise ValueError(f"expected an object at {field}.visualAnalysis")
    if visual.get("status") is not None and not _bounded_string(visual["status"], 16384):
        raise ValueError(f"expected a string at {field}.visualAnalysis.status")
    if "tags" in visual:
        _check_labels(visual["tags"], f"{field}.visualAnalysis.tags")
    tags = visual.get('openTags', [])
    validate_rows(tags, f'{field}.visualAnalysis.openTags', limit=8)
    for i, tag in enumerate(tags):
        if (not isinstance(tag, dict) or not _bounded_string(tag.get('name'), 256)
                or type(tag.get('supportFrames')) is not int or not 1 <= tag['supportFrames'] <= 256):
            raise ValueError(f'invalid {field}.visualAnalysis.openTags[{i}]')
    _check_frames(visual, f'{field}.visualAnalysis')
    groups = record.get('personGroupCandidates', [])
    validate_rows(groups, f'{field}.personGroupCandidates', limit=64)
    if groups and (scope is None or any(not isinstance(g, str) or not re.fullmatch(r'face-group-[0-9]{4,8}', g)
                                       for g in groups) or len(set(groups)) != len(groups)):
        raise ValueError(f'invalid or unscoped {field}.personGroupCandidates')
    for key, limit in [('name', 1024), ('path', 8192), ('folderPath', 8192)]:
        if key in record and not _bounded_string(record[key], limit):
            raise ValueError(f'invalid {field}.{key}')
    if 'path' in record and 'folderPath' in record and record['path'] != record['folderPath']:
        raise ValueError(f'conflicting paths at {field}')
    for key in ('size', 'dateModified'):
        if key in record and (type(record[key]) is not int or not 0 <= record[key] < 2**63):
            raise ValueError(f'invalid {field}.{key}')
    media = identity(record)
    if media and ('\0' in media or not _bounded_string(media, 8192)):
        raise ValueError(f'invalid {field}.mediaKey')
    phone = digest_field(record, 'phoneSha256')
    desktop = digest_field(record, 'desktopSha256')
    if phone and phone != desktop:
        raise ValueError(f'{field}.phoneSha256 requires matching desktopSha256')
    return desktop


def signature(row):
    path, alias = row.get("path"), row.get("folderPath")
    if path is not None and alias is not None and path != alias:
        return None
    path = path if path is not None else alias
    size, modified = row.get("size"), row.get("dateModified")
    name = row.get("name")
    if not isinstance(path, str) or not path.startswith("/") or "\x00" in path:
        return None
    parts = path[1:].split("/")
    if any(part in ("", ".", "..") for part in parts) or not isinstance(name, str) or parts[-1] != name:
        return None
    if type(size) is not int or type(modified) is not int or min(size, modified) <= 0:
        return None
    return path, size, modified


def preview(videos, result, *, require_labels=False):
    outcome, _ = preview_and_count(videos, result, require_labels=require_labels)
    return outcome


def preview_and_count(videos, result, *, require_labels=False):
    """Return the normal preview and the batch index's object count in one structural pass."""
    if not isinstance(result, dict) or type(result.get("schemaVersion")) is not int or result["schemaVersion"] != 1:
        raise ValueError("unsupported classification schemaVersion")
    records = result.get("results")
    for rows, field in ((videos, "videos"), (records, "results")):
        validate_rows(rows, field)
        if not all(isinstance(row, dict) for row in rows):
            raise ValueError(f"expected objects in {field}")
    object_count = report_objects(result)
    scope = _person_scope(result)
    by_key, by_signature = {}, {}
    trusted = [digest_field(video, 'sha256') for video in videos]
    for index, video in enumerate(videos):
        for lookup, value in ((by_key, identity(video)), (by_signature, signature(video))):
            if value is not None:
                lookup.setdefault(value, []).append(index)

    report, sources, targets = [], Counter(), Counter()
    for index, record in enumerate(records):
        if require_labels and "labels" not in record:
            raise ValueError(f"missing results[{index}].labels array")
        desktop = _validate_record(record, index, scope)
        key, stamp = identity(record), signature(record)
        if key is not None:
            sources[key] += 1
        hits = by_key.get(key, []) if key is not None else []
        candidates = hits or (by_signature.get(stamp, []) if stamp is not None else [])
        row = {"resultIndex": index, "status": "UNMATCHED"}
        if len(candidates) > 1:
            row["status"] = "AMBIGUOUS"
        elif candidates:
            target = candidates[0]
            target_key = identity(videos[target])
            if target_key is None or (hits and (stamp is None or stamp != signature(videos[target]))):
                row["status"] = "STALE_OR_UNVERIFIED"
            elif len(by_key[target_key]) != 1:
                row["status"] = "AMBIGUOUS"
            else:
                status = 'DIGEST_MISMATCH' if desktop and trusted[target] and desktop != trusted[target] else 'MATCHED'
                row.update(status=status, videoIndex=target, method="KEY" if hits else "PATH_SIZE_MTIME")
                targets[target] += 1
        report.append(row)

    # Resolve all claims first: even a skipped row can collide with another source/target.
    for record, row in zip(records, report):
        if sources[identity(record)] > 1 or targets[row.get("videoIndex")] > 1:
            row["status"] = "DUPLICATE_RESULT"
        elif record.get("visualAnalysis", {}).get("status") == "NO_FRAMES":
            row["status"] = "SKIPPED_NO_FRAMES"
        elif row['status'] != 'DIGEST_MISMATCH':
            continue
        row.pop("videoIndex", None)
        row.pop("method", None)
    counts = Counter(row["status"] for row in report)
    return {"counts": dict(counts), "records": report}, object_count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("current_manifest", type=Path)
    parser.add_argument("classification_result", type=Path)
    args = parser.parse_args()
    try:
        current = read_json(args.current_manifest)
        if isinstance(current, dict):
            current = current.get("videos")
        result = read_json(args.classification_result)
        print(json.dumps(preview(current, result, require_labels=True), indent=2))
    except (OSError, ValueError, TypeError) as error:
        parser.exit(2, f"Import preview failed: {error}\n")


if __name__ == "__main__":
    main()
