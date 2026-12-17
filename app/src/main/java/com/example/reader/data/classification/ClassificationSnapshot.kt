package com.example.reader.data.classification

// Set/Map.equals ignores order. Both map traversal and nested iteration must survive a
// lossless copy (backup or storage migration), so compare every ordered collection.
internal fun ClassificationState.matches(other: ClassificationState): Boolean =
    schemaVersion == other.schemaVersion &&
        classifications.keys.toList() == other.classifications.keys.toList() &&
        classifications.all { (key, row) -> row.matches(other.classifications.getValue(key)) } &&
        corrections.keys.toList() == other.corrections.keys.toList() &&
        corrections.all { (key, row) -> row.matches(other.corrections.getValue(key)) } &&
        personCorrections.matches(other.personCorrections) &&
        openLabelDecisions.matches(other.openLabelDecisions)

internal fun VideoClassification.matches(other: VideoClassification): Boolean =
    identity == other.identity && labels.matchesOrdered(other.labels) &&
        personGroups.matchesOrdered(other.personGroups) && openTags.matchesOrdered(other.openTags)

internal fun <T> Set<T>.matchesOrdered(other: Set<T>): Boolean = toList() == other.toList()

private fun <T> Map<VideoIdentity, Set<T>>.matches(other: Map<VideoIdentity, Set<T>>) =
    keys.toList() == other.keys.toList() && all { (key, values) -> values.matchesOrdered(other.getValue(key)) }

/** Full decoding builds a new table. Export checks each row against the frozen table in order,
 * so the strict round trip doesn't retain a second complete snapshot. */
private class SnapshotTable<K, V : Any>(expected: Map<K, V>?, private val same: (V, V) -> Boolean) {
    private val remaining = expected?.entries?.iterator()
    val rows = linkedMapOf<K, V>()

    fun add(key: K, value: V) {
        if (remaining == null) {
            requireJson(rows.put(key, value) == null)
        } else {
            requireJson(remaining.hasNext())
            val entry = remaining.next()
            requireJson(key == entry.key && same(entry.value, value))
        }
    }

    fun finish() = requireJson(remaining?.hasNext() != true)
}

/** Strictly decode v1/v2, or return [expected] after checking its version and all ordered rows. */
internal fun ClassificationJson.readSnapshot(expected: ClassificationState? = null): ClassificationState {
    val imported = SnapshotTable(expected?.classifications, VideoClassification::matches)
    val corrections = SnapshotTable(expected?.corrections, FixedLabelCorrection::matches)
    val overrides = SnapshotTable(expected?.personCorrections) { a, b -> a.matchesOrdered(b) }
    val decisions = SnapshotTable(expected?.openLabelDecisions) { a, b -> a.matchesOrdered(b) }
    val version = readSnapshotRows(imported::add, corrections::add, overrides::add, decisions::add)
    requireJson(expected == null || version == expected.schemaVersion)
    imported.finish()
    corrections.finish()
    overrides.finish()
    decisions.finish()
    return expected ?: ClassificationState(
        imported.rows, corrections.rows, overrides.rows, decisions.rows, schemaVersion = version,
    )
}

/** Share all v1/v2 field and envelope checks. Each consumer must reject duplicate row keys
 * and keep its result private until the entire input, including trailing bytes, is valid. */
internal fun ClassificationJson.readSnapshotRows(
    imported: (String, VideoClassification) -> Unit,
    corrections: (VideoIdentity, FixedLabelCorrection) -> Unit,
    overrides: (VideoIdentity, Set<PersonGroup>) -> Unit,
    decisions: (VideoIdentity, Set<OpenLabelDecision>) -> Unit,
    checkActive: () -> Unit = {},
): Int {
    var version: Long? = null
    var hasImports = false
    var hasCorrections = false
    val fixed = FixedCorrectionReader()
    obj { table ->
        when (table) {
            "schemaVersion" -> version = long()
            "corrections" -> {
                hasCorrections = true
                array(MAX_ROWS) {
                    checkActive()
                    val (id, row) = fixed.read(this)
                    corrections(id, row)
                }
            }
            "classifications", "personCorrections", "openLabelDecisions" -> {
                if (table == "classifications") hasImports = true
                array(MAX_ROWS) {
                    checkActive()
                    val fields = IdentityFields()
                    var labels: Set<ClassificationLabel>? = null
                    var groups: Set<PersonGroup>? = null
                    var tags = emptySet<OpenTag>()
                    var choices = emptySet<OpenLabelDecision>()
                    obj { field ->
                        when {
                            fields.read(this, field) -> Unit
                            field == "labels" && table == "classifications" ->
                                labels = uniqueArray(ClassificationLabel.entries.size) { ClassificationLabel.fromId(string(64)) }
                            field == "personGroups" && table in listOf("classifications", "personCorrections") ->
                                groups = this.groups(table == "personCorrections")
                            field == "openTags" && table == "classifications" -> tags = this.tags()
                            field == "decisions" && table == "openLabelDecisions" -> choices = this.choices()
                            else -> unsupported()
                        }
                    }
                    val id = fields.verifiedIdentity()
                    when (table) {
                        "classifications" -> {
                            val row = VideoClassification(id, labels ?: unsupported(), groups.orEmpty(), tags)
                            imported(id.mediaKey, row)
                        }
                        "personCorrections" -> overrides(id, groups ?: unsupported())
                        "openLabelDecisions" -> {
                            requireJson(choices.isNotEmpty())
                            decisions(id, choices)
                        }
                    }
                }
            }
            else -> unsupported()
        }
    }
    finish()
    requireJson(hasImports && hasCorrections)
    return fixed.finish(version)
}

private fun unsupported(): Nothing = invalidClassification("Unsupported or incomplete classification snapshot")

private fun ClassificationJson.groups(local: Boolean) = uniqueArray(64) {
    var scope: String? = null
    var id: String? = null
    obj {
        when (it) {
            "reportId" -> scope = string(36)
            "id" -> id = string(32)
            else -> unsupported()
        }
    }
    val member = id ?: unsupported()
    PersonGroup(reportUuid(scope ?: unsupported()), if (local && member == PersonGroup.LOCAL_GROUP) member else groupId(member))
}

private fun ClassificationJson.savedName() = string(32).also { requireJson(normalizeOpenLabel(it) == it) }

private fun ClassificationJson.tags(): Set<OpenTag> {
    val keys = hashSetOf<String>()
    return uniqueArray(MAX_OPEN_TAGS) {
        var name: String? = null
        var support: Long? = null
        obj {
            when (it) {
                "name" -> name = savedName()
                "supportFrames" -> support = long()
                else -> unsupported()
            }
        }
        val tag = name ?: unsupported()
        val frames = support ?: unsupported()
        requireJson(keys.add(openLabelKey(tag)) && frames in 1..MAX_OPEN_TAG_SUPPORT.toLong())
        OpenTag(tag, frames.toInt())
    }
}

private fun ClassificationJson.choices(): Set<OpenLabelDecision> {
    val keys = hashSetOf<String>()
    return uniqueArray(MAX_OPEN_LABEL_DECISIONS) {
        var name: String? = null
        var accepted: String? = null
        obj {
            when (it) {
                "candidate" -> name = savedName()
                "acceptedName" -> accepted = savedName()
                else -> unsupported()
            }
        }
        val candidate = name ?: unsupported()
        requireJson(keys.add(openLabelKey(candidate)))
        OpenLabelDecision(candidate, accepted)
    }
}
