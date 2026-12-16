"""Bounded JSON input for the desktop classification experiment."""
import json
import re


def digest_field(row, field):
    """Missing digests are supported; malformed supplied bindings must never become optional."""
    if field not in row:
        return None
    value = row[field]
    if not isinstance(value, str) or not re.fullmatch('[0-9a-fA-F]{64}', value):
        raise ValueError(f'invalid {field} SHA-256')
    return value.lower()


MAX_JSON_BYTES = 32 * 1024 * 1024
MAX_VIDEO_ROWS = 50_000
MAX_JSON_OBJECTS = 500_000


def _unique_object(pairs):
    obj = {}
    for key, value in pairs:
        if key in obj:
            raise ValueError("duplicate JSON object member")
        obj[key] = value
    return obj


def _invalid_constant(_value):
    raise ValueError("non-finite JSON number")


def read_json(path):
    with path.open("rb") as stream:
        return parse_json_bytes(stream.read(MAX_JSON_BYTES + 1))


def parse_json_bytes(data):
    if len(data) > MAX_JSON_BYTES:
        raise ValueError("JSON input exceeds 32 MiB")
    try:
        count = 0

        def bounded_object(pairs):
            nonlocal count
            count += 1
            if count > MAX_JSON_OBJECTS:
                raise ValueError("JSON contains too many objects")
            return _unique_object(pairs)

        return json.loads(data.decode("utf-8-sig"), object_pairs_hook=bounded_object,
                          parse_constant=_invalid_constant)
    except RecursionError as exc:
        raise ValueError("JSON input is nested too deeply") from exc


def validate_rows(rows, field, *, limit=MAX_VIDEO_ROWS):
    if not isinstance(rows, list):
        raise ValueError(f"expected a {field} array")
    if len(rows) > limit:
        raise ValueError(f"{field} exceeds {limit} rows; split into batches")


def media_key(row):
    key, uri = row.get("mediaKey"), row.get("uri")
    for value in (key, uri):
        if value is not None and (not isinstance(value, str) or not value.strip()):
            raise ValueError("mediaKey/uri must be a non-empty string when present")
    if key is not None and uri is not None and key != uri:
        raise ValueError("mediaKey and uri disagree")
    return key or uri
