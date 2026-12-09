#!/usr/bin/env python3
"""Dry-run matching of classification results against a fresh video manifest."""
from __future__ import annotations

import argparse
import json
from pathlib import Path

if __package__:
    from .video_manifest_io import media_key as identity, read_json, validate_rows
else:
    from video_manifest_io import media_key as identity, read_json, validate_rows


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


def preview(videos, result):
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

    report, claims = [], {}
    for index, record in enumerate(records):
        key, stamp = identity(record), signature(record)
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
                claims.setdefault(target, []).append(row)
        report.append(row)
    for rows in claims.values():
        if len(rows) > 1:
            for row in rows:
                row["status"] = "DUPLICATE_RESULT"
                row.pop("videoIndex")
                row.pop("method")
    counts = {}
    for row in report:
        status = row["status"]
        counts[status] = counts.get(status, 0) + 1
    return {"counts": counts, "records": report}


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
        print(json.dumps(preview(current, result), indent=2))
    except (OSError, ValueError, TypeError) as error:
        parser.exit(2, f"Import preview failed: {error}\n")


if __name__ == "__main__":
    main()
