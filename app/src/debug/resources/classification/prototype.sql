PRAGMA application_id = 1347969841;
PRAGMA user_version = 1;

CREATE TABLE meta (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    sourceDigest TEXT,
    baseline INTEGER NOT NULL CHECK(baseline = 1),
    generation INTEGER NOT NULL CHECK(typeof(generation) = 'integer' AND generation >= baseline)
);
CREATE TABLE identity (
    i INTEGER PRIMARY KEY,
    mediaKey TEXT NOT NULL,
    name TEXT NOT NULL,
    path TEXT NOT NULL,
    size INTEGER NOT NULL CHECK(typeof(size) = 'integer' AND size > 0),
    dateModified INTEGER NOT NULL CHECK(typeof(dateModified) = 'integer' AND dateModified > 0),
    UNIQUE(mediaKey, name, path, size, dateModified),
    UNIQUE(i, mediaKey)
);
CREATE INDEX by_stamp ON identity(name, path, size, dateModified);
CREATE TABLE imported (
    i INTEGER PRIMARY KEY,
    mediaKey TEXT NOT NULL UNIQUE,
    pos INTEGER NOT NULL UNIQUE CHECK(pos >= 0),
    FOREIGN KEY(i, mediaKey) REFERENCES identity(i, mediaKey)
);
CREATE TABLE label (
    i INTEGER NOT NULL REFERENCES imported(i) ON DELETE CASCADE,
    id TEXT NOT NULL,
    pos INTEGER NOT NULL CHECK(pos >= 0),
    PRIMARY KEY(i, id), UNIQUE(i, pos)
);
CREATE INDEX by_label ON label(id, i);
CREATE TABLE reported_group (
    i INTEGER NOT NULL REFERENCES imported(i) ON DELETE CASCADE,
    scope TEXT NOT NULL, localId TEXT NOT NULL,
    pos INTEGER NOT NULL CHECK(pos BETWEEN 0 AND 63),
    PRIMARY KEY(i, scope, localId), UNIQUE(i, pos)
);
CREATE INDEX by_reported_group ON reported_group(scope, localId, i);
CREATE TABLE tag (
    i INTEGER NOT NULL REFERENCES imported(i) ON DELETE CASCADE,
    key TEXT NOT NULL, name TEXT NOT NULL,
    supportFrames INTEGER NOT NULL CHECK(typeof(supportFrames) = 'integer' AND supportFrames BETWEEN 1 AND 256),
    pos INTEGER NOT NULL CHECK(pos BETWEEN 0 AND 7),
    PRIMARY KEY(i, key), UNIQUE(i, pos)
);
CREATE INDEX by_tag ON tag(key, i);
CREATE TABLE excluded (
    i INTEGER NOT NULL REFERENCES identity(i),
    id TEXT NOT NULL,
    mapPos INTEGER NOT NULL CHECK(mapPos >= 0),
    pos INTEGER NOT NULL CHECK(pos >= 0),
    PRIMARY KEY(i, id), UNIQUE(i, pos)
);
CREATE INDEX excluded_order ON excluded(mapPos, pos);
CREATE TABLE person_override (
    i INTEGER PRIMARY KEY REFERENCES identity(i),
    pos INTEGER NOT NULL UNIQUE CHECK(pos >= 0)
);
CREATE TABLE override_group (
    i INTEGER NOT NULL REFERENCES person_override(i) ON DELETE CASCADE,
    scope TEXT NOT NULL, localId TEXT NOT NULL,
    pos INTEGER NOT NULL CHECK(pos BETWEEN 0 AND 63),
    PRIMARY KEY(i, scope, localId), UNIQUE(i, pos)
);
CREATE INDEX by_override_group ON override_group(scope, localId, i);
CREATE TABLE decision (
    i INTEGER NOT NULL REFERENCES identity(i),
    candidateKey TEXT NOT NULL, candidate TEXT NOT NULL,
    acceptedName TEXT, acceptedKey TEXT,
    mapPos INTEGER NOT NULL CHECK(mapPos >= 0),
    pos INTEGER NOT NULL CHECK(pos BETWEEN 0 AND 127),
    CHECK((acceptedName IS NULL) = (acceptedKey IS NULL)),
    PRIMARY KEY(i, candidateKey), UNIQUE(i, pos)
);
CREATE INDEX decision_order ON decision(mapPos, pos);
CREATE INDEX by_accepted ON decision(acceptedKey, i);
