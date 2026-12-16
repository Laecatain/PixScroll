#!/usr/bin/env python3
"""Offline rule-based video classification prototype for PixScroll.

Input: JSON array or {"videos": [...]} with name/path/size/dateModified fields.
Output: {schemaVersion, classifierVersion, results: [...]}

This prototype deliberately does not decode videos or use a model. It provides a
stable manifest format and explainable baseline before adding a desktop model.
"""
from __future__ import annotations

import argparse
import json
import re
from pathlib import Path
from typing import Any

if __package__:
    from .video_manifest_io import MAX_JSON_BYTES, media_key, read_json, validate_rows
else:
    from video_manifest_io import MAX_JSON_BYTES, media_key, read_json, validate_rows

CLASSIFIER_VERSION = "rules-v4"

# Match only these compounds within one path component. Keep the original
# identity fields untouched and leave unrelated occurrences of "action" alone.
LIVE_ACTION = re.compile(r"(?<![a-z0-9])live[ ._-]*action(?![a-z0-9])")
SCREEN_RECORD = re.compile(r"(?<![a-z0-9])screen[ ._-]*record(?:ing)?(?![a-z0-9])")

RULES = {
    "content_form": [
        ("ANIMATION", ["anime", "动画", "番剧", "二次元", "ova", "tv版"]),
        ("LIVE_ACTION", ["真人", "live action", "cosplay"]),
        ("GAMEPLAY", ["gameplay", "游戏实况", "游戏攻略"]),
        ("CGI_3D", ["mmd"]),
        ("SCREEN_RECORDING", ["screenrecord", "screen_record", "录屏", "截屏"]),
        ("STREAM_CLIP", ["直播", "录播", "stream"]),
        ("MUSIC_VIDEO", ["mv", "music", "演唱会", "演出"]),
    ],
    "anime_detail": [
        ("ANIME_SERIES", ["番剧", "tv版"]),
        ("ANIME_MOVIE", ["剧场版", "movie", "film", "theatrical"]),
        ("MAD_AMV", ["mad", "amv", "混剪", "剪辑"]),
        ("OP_ED_PV", [" op ", " ed ", "op_", "ed_", "pv", "预告"]),
        ("VTUBER", ["vtuber", "v-tuber", "虚拟主播"]),
        ("COSPLAY", ["cosplay", "cos"]),
        ("SUBTITLED", ["字幕", "sub", "chs", "简中", "中字"]),
    ],
    "topic_scene": [
        ("ACTION", ["action", "战斗", "fight", "打斗"]),
        ("FANTASY", ["fantasy", "奇幻", "魔法", "异世界"]),
        ("SCI_FI", ["sci-fi", "科幻", "机甲", "未来"]),
        ("TRAVEL", ["旅行", "旅游", "vlog", "景点"]),
        ("TUTORIAL", ["tutorial", "教程", "教学", "课程", "lesson"]),
        ("SPORTS", ["sport", "体育", "足球", "篮球"]),
    ],
    "source": [
        ("CAMERA", ["dcim", "camera", "img_", "vid_"]),
        ("DOWNLOAD", ["download", "downloads", "下载"]),
        ("MESSAGING_APP", ["telegram", "wechat", "qq", "微信"]),
        ("BILIBILI", ["bilibili", "哔哩", "b站"]),
        ("YOUTUBE", ["youtube", "youtu"]),
        ("SCREEN_CAPTURE", ["screenrecord", "screen_record", "录屏"]),
    ],
}

DIMENSION_NAMES = {
    "content_form": "内容形态",
    "anime_detail": "二次元细分",
    "topic_scene": "题材/场景",
    "source": "来源",
    "technical": "技术属性",
}


def normalize(value: Any) -> str:
    return str(value or "").replace("\\", "/").lower()


def keyword_matches(text: str, keyword: str) -> bool:
    """Match CJK by substring, but avoid short ASCII substring false positives."""
    key = normalize(keyword).strip()
    if not key:
        return False
    if any(ord(ch) > 127 for ch in key):
        return key in text
    suffix = "" if key.endswith("_") else r"(?![a-z0-9])"
    return re.search(r"(?<![a-z0-9])" + re.escape(key) + suffix, text) is not None


def add_label(labels: list[dict[str, Any]], label_id: str, dimension: str,
              confidence: float, evidence: list[str], source: str = "RULE") -> None:
    existing = next((x for x in labels if x["id"] == label_id), None)
    if existing:
        existing["confidence"] = max(existing["confidence"], confidence)
        existing["evidence"] = sorted(set(existing["evidence"] + evidence))
        return
    labels.append({
        "id": label_id,
        "dimension": dimension,
        "confidence": round(confidence, 3),
        "source": source,
        "evidence": sorted(set(evidence)),
    })


def classify(video: dict[str, Any]) -> dict[str, Any]:
    if not isinstance(video, dict):
        raise ValueError("expected a video object")
    key = media_key(video)
    for field in ("name", "path", "folderPath"):
        value = video.get(field)
        if value is not None and not isinstance(value, str):
            raise ValueError(f"{field} must be a string")
    for field in ("width", "height", "size", "dateModified"):
        value = video.get(field)
        if value is not None and (type(value) is not int or value < 0):
            raise ValueError(f"{field} must be a non-negative integer")
    name = normalize(video.get("name"))
    path = normalize(video.get("path") or video.get("folderPath"))
    fields = tuple(SCREEN_RECORD.sub("screen_record", LIVE_ACTION.sub("live action", field))
                   for field in (name, path))
    topic_fields = tuple(LIVE_ACTION.sub(" / ", field) for field in fields)
    labels: list[dict[str, Any]] = []

    for dimension, rules in RULES.items():
        for label_id, keywords in rules:
            evidence_fields = topic_fields if label_id == "ACTION" else fields
            hits = [keyword for keyword in keywords if any(keyword_matches(field, keyword) for field in evidence_fields)]
            if hits:
                confidence = 0.9 if dimension in ("source", "anime_detail") else 0.82
                add_label(labels, label_id, DIMENSION_NAMES[dimension], confidence, hits)

    if not any(label["id"] == "ANIMATION" for label in labels):
        labels = [label for label in labels if label["id"] not in {"ANIME_MOVIE", "ANIME_SERIES"}]
    elif re.search(r"(?<![a-z0-9])s\d+e\d+(?![a-z0-9])", name):
        add_label(labels, "ANIME_SERIES", "二次元细分", 0.9, ["season_episode_pattern"])

    width = int(video.get("width") or 0)
    height = int(video.get("height") or 0)
    if width and height:
        if height * 100 > width * 115:
            add_label(labels, "VERTICAL", "技术属性", 0.99, [f"ratio={width}:{height}"])
        elif width * 100 > height * 115:
            add_label(labels, "HORIZONTAL", "技术属性", 0.99, [f"ratio={width}:{height}"])
        if max(width, height) >= 1920:
            add_label(labels, "HD", "技术属性", 0.99, [f"longestEdge={max(width, height)}"])

    size = int(video.get("size") or 0)
    if size >= 2 * 1024 * 1024 * 1024:
        add_label(labels, "LARGE_FILE", "技术属性", 0.99, ["size>=2GiB"])

    if not labels:
        add_label(labels, "UNKNOWN", "内容形态", 0.2, ["no_rule_match"])

    forms = [x["id"] for x in labels if x["dimension"] == "内容形态" and x["id"] != "UNKNOWN"]
    primary = forms[0] if len(forms) == 1 else "UNKNOWN"
    return {
        "mediaKey": key,
        "name": video.get("name") or "",
        "path": video.get("path") or video.get("folderPath", ""),
        "size": size,
        "dateModified": video.get("dateModified", 0),
        "primaryLabel": primary,
        "labels": labels,
        "status": "AUTO" if len(forms) == 1 else "REVIEW",
        "classifierVersion": CLASSIFIER_VERSION,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Classify a PixScroll video manifest using explainable rules.")
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    try:
        payload = read_json(args.input)
        videos = payload.get("videos") if isinstance(payload, dict) else payload
        validate_rows(videos, "videos")
        results = []
        for index, video in enumerate(videos):
            try:
                results.append(classify(video))
            except ValueError as exc:
                raise ValueError(f"videos[{index}]: {exc}") from exc
        result = {"schemaVersion": 1, "classifierVersion": CLASSIFIER_VERSION, "results": results}
        encoded = (json.dumps(result, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
        if len(encoded) > MAX_JSON_BYTES:
            raise ValueError("classification output exceeds 32 MiB; split the manifest into batches")
        with args.output.open("xb") as output:
            output.write(encoded)
    except (OSError, ValueError) as error:
        parser.exit(2, f"Classification failed: {error}\n")


if __name__ == "__main__":
    main()
