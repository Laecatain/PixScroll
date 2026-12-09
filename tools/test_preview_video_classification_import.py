from tools.preview_video_classification_import import preview
from tools.video_manifest_io import MAX_JSON_BYTES, MAX_VIDEO_ROWS, parse_json_bytes, validate_rows


def run():
    base = {"mediaKey": "content://original", "path": "/Movies/A/clip.mp4", "name": "clip.mp4", "size": 123, "dateModified": 456}
    result = {"schemaVersion": 1, "results": [base]}
    cases = [
        ([base], "MATCHED", "KEY"),
        ([dict(base, mediaKey="content://reindexed")], "MATCHED", "PATH_SIZE_MTIME"),
        ([dict(base, size=999)], "STALE_OR_UNVERIFIED", None),
        ([dict(base, name=None)], "STALE_OR_UNVERIFIED", None),
        ([dict(base, mediaKey="other", name="different.mp4")], "UNMATCHED", None),
        ([dict(base, mediaKey="other", path="/Movies/B/clip.mp4")], "UNMATCHED", None),
        ([dict(base, mediaKey="new1"), dict(base, mediaKey="new2")], "AMBIGUOUS", None),
    ]
    for manifest, status, method in cases:
        row = preview(manifest, result)["records"][0]
        assert row["status"] == status, row
        assert row.get("method") == method, row
    assert preview([base], dict(result, results=[base, base]))["counts"] == {"DUPLICATE_RESULT": 2}
    try:
        preview([base], dict(result, schemaVersion=2))
    except ValueError:
        pass
    else:
        raise AssertionError("unsupported schema accepted")
    for invalid in (dict(base, mediaKey=False), dict(base, uri="content://conflict")):
        try:
            preview([base], dict(result, results=[invalid]))
        except ValueError:
            continue
        raise AssertionError("invalid identity accepted")
    directory = dict(base, path="/Movies/A")
    assert preview([directory], dict(result, results=[directory]))["counts"] == {"STALE_OR_UNVERIFIED": 1}
    literal = dict(base, path="/Movies/A/sub\\clip.mp4", name="sub\\clip.mp4")
    split = dict(base, mediaKey="other", path="/Movies/A/sub/clip.mp4")
    assert preview([split], dict(result, results=[literal]))["counts"] == {"UNMATCHED": 1}
    try:
        preview([], dict(result, results=[{}] * (MAX_VIDEO_ROWS + 1)))
    except ValueError as error:
        assert "exceeds" in str(error)
    else:
        raise AssertionError("oversized result array accepted")
    validate_rows([{}], "videos", limit=1)
    print("14 import preview cases passed")


def test_json_input():
    for data in (b'{"size":1,"size":2}', b'{"size":NaN}', b'[' * 5000 + b']' * 5000,
                 b' ' * (MAX_JSON_BYTES + 1)):
        try:
            parse_json_bytes(data)
        except ValueError:
            continue
        raise AssertionError("invalid JSON accepted")
    print("4 JSON input cases passed")


if __name__ == "__main__":
    run()
    test_json_input()
