from tools import classify_video_manifest as classifier


def test_anime_path_and_filename():
    result = classifier.classify({"uri": "content://1", "name": "[番剧] S01E03 [中字].mp4", "path": "/Download/Anime/", "width": 1920, "height": 1080})
    ids = {label["id"] for label in result["labels"]}
    assert result["primaryLabel"] == "ANIMATION"
    assert {"ANIME_SERIES", "SUBTITLED", "DOWNLOAD", "HORIZONTAL", "HD"} <= ids
    assert result["status"] == "AUTO"


def test_camera_travel_video():
    result = classifier.classify({"uri": "content://2", "name": "IMG_20250101_旅行.mp4", "path": "/DCIM/Camera/", "width": 1080, "height": 1920, "size": 3 * 1024 ** 3})
    ids = {label["id"] for label in result["labels"]}
    assert result["primaryLabel"] == "UNKNOWN"
    assert result["status"] == "REVIEW"
    assert {"CAMERA", "TRAVEL", "VERTICAL", "LARGE_FILE"} <= ids


def test_short_ascii_tokens_do_not_match_inside_words():
    result = classifier.classify({"name": "unknown_clip.mp4", "path": "/Movies/Misc/", "width": 1280, "height": 720})
    ids = {label["id"] for label in result["labels"]}
    assert "ANIME_MOVIE" not in ids
    assert "SUBTITLED" not in ids
    assert result["primaryLabel"] == "UNKNOWN"
    assert result["status"] == "REVIEW"
    assert result["mediaKey"] is None


def test_conflicting_forms_require_review():
    result = classifier.classify({"name": "动画与真人.mp4"})
    assert result["primaryLabel"] == "UNKNOWN"
    assert result["status"] == "REVIEW"


def test_live_action_does_not_imply_stream_or_action_genre():
    result = classifier.classify({"name": "Live Action.mp4"})
    assert result["primaryLabel"] == "LIVE_ACTION"
    assert {label["id"] for label in result["labels"]} == {"LIVE_ACTION"}


def test_anime_movie_requires_animation_evidence():
    assert "ANIME_MOVIE" not in {label["id"] for label in classifier.classify({"name": "Movie.mp4"})["labels"]}
    assert "ANIME_MOVIE" in {label["id"] for label in classifier.classify({"name": "动画 Movie.mp4"})["labels"]}


def test_invalid_rows():
    for row in (None, {"width": -1}, {"height": "1080p"}, {"size": "123"}, {"dateModified": True}):
        try:
            classifier.classify(row)
        except ValueError:
            continue
        raise AssertionError(f"invalid row accepted: {row!r}")


if __name__ == "__main__":
    test_anime_path_and_filename()
    test_camera_travel_video()
    test_short_ascii_tokens_do_not_match_inside_words()
    test_conflicting_forms_require_review()
    test_live_action_does_not_imply_stream_or_action_genre()
    test_anime_movie_requires_animation_evidence()
    test_invalid_rows()
    assert classifier.classify({"name": "live", "path": "action"})["primaryLabel"] == "UNKNOWN"
    assert classifier.classify({"width": 10**400, "height": 10**401})["status"] == "REVIEW"
    print("9 classification tests passed")
