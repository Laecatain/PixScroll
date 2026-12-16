package com.example.reader.data.classification

// Set/Map.equals ignores order. Both map traversal and nested iteration must survive a
// lossless copy (backup or storage migration), so compare every ordered collection.
internal fun ClassificationState.matches(other: ClassificationState): Boolean =
    classifications.keys.toList() == other.classifications.keys.toList() &&
        classifications.all { (key, row) -> row.matches(other.classifications.getValue(key)) } &&
        corrections.matches(other.corrections) && personCorrections.matches(other.personCorrections) &&
        openLabelDecisions.matches(other.openLabelDecisions)

internal fun VideoClassification.matches(other: VideoClassification): Boolean =
    identity == other.identity && labels.matchesOrdered(other.labels) &&
        personGroups.matchesOrdered(other.personGroups) && openTags.matchesOrdered(other.openTags)

internal fun <T> Set<T>.matchesOrdered(other: Set<T>): Boolean = toList() == other.toList()

private fun <T> Map<VideoIdentity, Set<T>>.matches(other: Map<VideoIdentity, Set<T>>) =
    keys.toList() == other.keys.toList() && all { (key, values) -> values.matchesOrdered(other.getValue(key)) }

// The live reader skips extensions, coalesces tags and treats missing files as empty.
// Use the same bounded parser and field validators, but reject anything we could lose.
internal fun ClassificationJson.readSnapshot(): ClassificationState {
    val imported = linkedMapOf<String, VideoClassification>()
    val excluded = linkedMapOf<VideoIdentity, Set<ClassificationLabel>>()
    val overrides = linkedMapOf<VideoIdentity, Set<PersonGroup>>()
    val decisions = linkedMapOf<VideoIdentity, Set<OpenLabelDecision>>()
    var version: Long? = null
    var hasImports = false
    var hasCorrections = false
    obj { table ->
        when (table) {
            "schemaVersion" -> version = long()
            "classifications", "corrections", "personCorrections", "openLabelDecisions" -> {
                if (table == "classifications") hasImports = true
                if (table == "corrections") hasCorrections = true
                array(MAX_ROWS) {
                    val fields = IdentityFields()
                    var labels: Set<ClassificationLabel>? = null
                    var groups: Set<PersonGroup>? = null
                    var tags = emptySet<OpenTag>()
                    var choices = emptySet<OpenLabelDecision>()
                    obj { field ->
                        when {
                            fields.read(this, field) -> Unit
                            field == "labels" && table in listOf("classifications", "corrections") ->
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
                            requireJson(imported.put(id.mediaKey, row) == null)
                        }
                        "corrections" -> requireJson(!labels.isNullOrEmpty() && excluded.put(id, labels.orEmpty()) == null)
                        "personCorrections" -> requireJson(overrides.put(id, groups ?: unsupported()) == null)
                        "openLabelDecisions" -> requireJson(choices.isNotEmpty() && decisions.put(id, choices) == null)
                    }
                }
            }
            else -> unsupported()
        }
    }
    finish()
    requireJson(version == 1L && hasImports && hasCorrections)
    return ClassificationState(imported, excluded, overrides, decisions)
}

private fun unsupported(): Nothing = invalidClassification("Unsupported or incomplete v1 snapshot")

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
