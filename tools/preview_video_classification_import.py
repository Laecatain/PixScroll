#!/usr/bin/env python3
"""Dry-run matching of classification results against a fresh video manifest."""
from __future__ import annotations

import argparse
import json
from collections import Counter
from pathlib import Path

if __package__:
    from .video_manifest_io import media_key as identity, read_json, validate_rows
else:
    from video_manifest_io import media_key as identity, read_json, validate_rows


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


def _validate_record(record, index):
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
    if visual.get("status") is not None and not isinstance(visual["status"], str):
        raise ValueError(f"expected a string at {field}.visualAnalysis.status")
    if "tags" in visual:
        _check_labels(visual["tags"], f"{field}.visualAnalysis.tags")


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
    if not isinstance(result, dict) or type(result.get("schemaVersion")) is not int or result["schemaVersion"] != 1:
        raise ValueError("unsupported classification schemaVersion")
    records = result.get("results")
    for rows, field in ((videos, "videos"), (records, "results")):
        validate_rows(rows, field)
        if not all(isinstance(row, dict) for row in rows):
            raise ValueError(f"expected objects in {field}")
    by_key, by_signature = {}, {}
    for index, video in enumerate(videos):
        for lookup, value in ((by_key, identity(video)), (by_signature, signature(video))):
            if value is not None:
                lookup.setdefault(value, []).append(index)

    report, sources, targets = [], Counter(), Counter()
    for index, record in enumerate(records):
        if require_labels and "labels" not in record:
            raise ValueError(f"missing results[{index}].labels array")
        _validate_record(record, index)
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
            if hits and (stamp is None or stamp != signature(videos[target])):
                row["status"] = "STALE_OR_UNVERIFIED"
            else:
                row.update(status="MATCHED", videoIndex=target, method="KEY" if hits else "PATH_SIZE_MTIME")
                targets[target] += 1
        report.append(row)

    # Resolve all claims first: even a skipped row can collide with another source/target.
    for record, row in zip(records, report):
        if sources[identity(record)] > 1 or targets[row.get("videoIndex")] > 1:
            row["status"] = "DUPLICATE_RESULT"
        elif record.get("visualAnalysis", {}).get("status") == "NO_FRAMES":
            row["status"] = "SKIPPED_NO_FRAMES"
        else:
            continue
        row.pop("videoIndex", None)
        row.pop("method", None)
    counts = Counter(row["status"] for row in report)
    return {"counts": dict(counts), "records": report}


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
