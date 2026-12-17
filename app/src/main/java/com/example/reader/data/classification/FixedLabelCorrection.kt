package com.example.reader.data.classification

import com.example.reader.data.classification.ClassificationLabel.*

private val manualForms = setOf(ANIMATION, LIVE_ACTION, GAMEPLAY, CGI_3D, SCREEN_RECORDING, STREAM_CLIP, MUSIC_VIDEO)

internal fun availableManualForms(
    imported: Set<ClassificationLabel>, added: Set<ClassificationLabel>,
): Set<ClassificationLabel> = immutableSet(manualForms.filterNot { it in imported || it in added })

/** Both decisions follow the same owner through import, conflict resolution and restore. */
internal class FixedLabelCorrection(
    excluded: Set<ClassificationLabel>,
    added: Set<ClassificationLabel> = emptySet(),
) {
    val excluded = if (excluded.isEmpty()) emptySet() else immutableSet(excluded)
    val added = if (added.isEmpty()) emptySet() else immutableSet(added)

    fun validate() {
        requireJson(excluded.isNotEmpty() || added.isNotEmpty())
        requireJson(added.all { it in manualForms && it !in excluded })
    }

    fun effective(imported: Set<ClassificationLabel>): Set<ClassificationLabel> {
        val labels = imported - excluded
        if (added.isEmpty()) return immutableSet(labels)
        return immutableSet(labels - UNKNOWN + added)
    }

    fun matches(other: FixedLabelCorrection): Boolean =
        excluded.matchesOrdered(other.excluded) && added.matchesOrdered(other.added)

    override fun equals(other: Any?) = this === other || other is FixedLabelCorrection && matches(other)
    override fun hashCode() = 31 * excluded.hashCode() + added.hashCode()
}

internal fun minimumSchema(rows: Map<VideoIdentity, FixedLabelCorrection>): Int =
    if (rows.values.any { it.added.isNotEmpty() }) 2 else 1

/** Read one table in a single pass. The enclosing version may follow the last row. */
internal class FixedCorrectionReader {
    private var rowVersion: Int? = null

    fun read(json: ClassificationJson): Pair<VideoIdentity, FixedLabelCorrection> {
        val identity = IdentityFields()
        var excluded: Set<ClassificationLabel>? = null
        var added: Set<ClassificationLabel>? = null
        json.obj { field ->
            when {
                identity.read(json, field) -> Unit
                field == "labels" -> excluded = json.uniqueArray(ClassificationLabel.entries.size) {
                    ClassificationLabel.fromId(json.string(64))
                }
                field == "addedLabels" -> added = json.uniqueArray(manualForms.size) {
                    ClassificationLabel.fromId(json.string(64))
                }
                else -> invalidClassification("Unsupported fixed correction field")
            }
        }
        val format = if (added == null) 1 else 2
        requireJson(rowVersion == null || rowVersion == format)
        rowVersion = format
        val row = FixedLabelCorrection(excluded ?: invalidClassification("Missing excluded labels"), added.orEmpty())
        row.validate()
        return identity.verifiedIdentity() to row
    }

    fun finish(version: Long?): Int {
        val format = when (version) {
            1L -> 1
            2L -> 2
            else -> invalidClassification("Unsupported classification storage version")
        }
        requireJson(rowVersion == null || rowVersion == format)
        return format
    }
}
