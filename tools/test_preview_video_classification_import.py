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


def test_import_precedence():
    first = dict(mediaKey="new1", path="/A/clip.mp4", name="clip.mp4", size=123, dateModified=456)
    second = dict(first, mediaKey="new2", path="/B/clip.mp4")
    no_frames = dict(first, labels=[], visualAnalysis={"status": "NO_FRAMES", "tags": []})

    def check(rows, *expected):
        outcome = preview([first, second], {"schemaVersion": 1, "results": rows})
        assert [row["status"] for row in outcome["records"]] == list(expected), outcome
        for row in outcome["records"]:
            if row["status"] != "MATCHED":
                assert set(row) == {"status", "resultIndex"}, row

    duplicate = "DUPLICATE_RESULT"
    skip = "SKIPPED_NO_FRAMES"
    # A repeated old source (including uri aliases) can resolve to two different current files.
    other = dict(second, uri="old")
    del other["mediaKey"]
    check([dict(first, mediaKey="old"), other], duplicate, duplicate)
    check([dict(no_frames, mediaKey="old"), other, first], duplicate, duplicate, duplicate)
    check([no_frames, dict(first, mediaKey="old")], duplicate, duplicate)
    check([no_frames, dict(first, size=999)], duplicate, duplicate)
    check([no_frames, second], skip, "MATCHED")
    check([dict(no_frames, size=999)], skip)
    check([dict(no_frames, mediaKey="old", size=999)], skip)
    check([dict(first, mediaKey=None), dict(second, mediaKey=None)], "MATCHED", "MATCHED")
    check([dict(first, visualAnalysis={"status": "LIMITED_SAMPLE"})], "MATCHED")
    print("9 import precedence cases passed")


def test_fixed_labels():
    base = dict(mediaKey="key", path="/a.mp4", name="a.mp4", size=1, dateModified=2)
    valid = dict(base, primaryLabel="UNKNOWN", labels=[{"id": "TRAVEL"}],
                 visualAnalysis={"tags": [{"id": "WHITE_HAIR"}, {"id": "TRAVEL"}, {"id": "GAME_HUD"}]})
    result = {"schemaVersion": 1, "results": [valid]}
    assert preview([base], result)["counts"] == {"MATCHED": 1}
    invalid = [{"primaryLabel": value} for value in (None, "invalid", [], "travel")]
    invalid.extend([{"visualAnalysis": None}, {"visualAnalysis": {"status": 42}}])
    for labels in (None, {}, ["TRAVEL"], [{}], [{"id": []}], [{"id": "UNSUPPORTED"}], [{"id": "HD"}] * 2):
        invalid.extend([{"labels": labels}, {"visualAnalysis": {"tags": labels, "status": "NO_FRAMES"}}])
    for patch in invalid:
        try:
            preview([], dict(result, results=[valid, {**valid, **patch}]))
        except ValueError as error:
            assert "results[1]" in str(error), error
        else:
            raise AssertionError(f"invalid fixed label accepted: {patch}")
    print(f"{1 + len(invalid)} fixed label cases passed")


def test_cli_requires_labels():
    from io import StringIO
    from unittest.mock import patch
    from tools.preview_video_classification_import import main

    base = dict(mediaKey="key", path="/a.mp4", name="a.mp4", size=1, dateModified=2)
    report = {"schemaVersion": 1, "results": [base]}
    assert preview([base], report)["counts"] == {"MATCHED": 1}
    with patch("sys.argv", ["preview", "current.json", "result.json"]), patch(
        "tools.preview_video_classification_import.read_json", side_effect=[[base], report]
    ), patch("sys.stderr", new_callable=StringIO) as error:
        try:
            main()
        except SystemExit as exit_status:
            assert exit_status.code == 2 and "results[0].labels" in error.getvalue()
        else:
            raise AssertionError("CLI accepted missing labels")
    report["results"] = [dict(base, labels=[])]
    assert preview([base], report, require_labels=True)["counts"] == {"MATCHED": 1}
    print("3 label compatibility cases passed")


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
    test_import_precedence()
    test_fixed_labels()
    test_cli_requires_labels()
    test_json_input()
