package com.example.reader.data.classification

/**
 * A side-effect-free restore plan tied to one repository version. The archive and local
 * states it was built from are immutable, and there is no public constructor, so counts
 * cannot be edited independently of the rows that will be saved.
 *
 * The four table counts describe rows in the archive. Added, conflict and unchanged
 * counts cover all four tables: missing primary keys are added, rows equal including
 * their ordered collections are unchanged, and existing rows with different identities
 * or values (including collection order) stay local and count as conflicts.
 */
class ClassificationRestorePreview internal constructor(
    internal val owner: Any,
    internal val base: ClassificationState,
    internal val merged: ClassificationState,
    internal val revision: Long,
    val videoCount: Int,
    val correctionCount: Int,
    val personCorrectionCount: Int,
    val decisionCount: Int,
    val addedCount: Int,
    val conflictCount: Int,
    val unchangedCount: Int,
)

internal data class ClassificationRestorePlan(
    val state: ClassificationState,
    val videoCount: Int,
    val correctionCount: Int,
    val personCorrectionCount: Int,
    val decisionCount: Int,
    val addedCount: Int,
    val conflictCount: Int,
    val unchangedCount: Int,
)

/** Existing rows can be discarded immediately after comparison. Their keys still have to
 * participate in archive duplicate detection, even when the first occurrence conflicts. */
private class RestoreTable<K, V : Any>(
    private val local: Map<K, V>,
    private val same: (V, V) -> Boolean,
) {
    private val seenLocal = hashSetOf<K>()
    private val additions = linkedMapOf<K, V>()
    var conflicts = 0
        private set
    val added get() = additions.size
    val count get() = seenLocal.size + added

    fun accept(key: K, value: V) {
        val prior = local[key]
        if (prior == null) {
            requireJson(additions.put(key, value) == null)
            if (local.size + added > MAX_ROWS) throw ClassificationCapacityException(ClassificationLimit.ROWS)
        } else {
            requireJson(seenLocal.add(key))
            if (!same(prior, value)) conflicts++
        }
    }

    fun merged(): Map<K, V> = when {
        additions.isEmpty() -> local
        local.isEmpty() -> additions
        else -> local + additions
    }
}

/** Only missing keys are appended, in archive order. Never replace or rebind local rows. */
internal fun planClassificationRestore(
    current: ClassificationState,
    backup: ClassificationJson,
    checkActive: () -> Unit = {},
): ClassificationRestorePlan {
    val videos = RestoreTable(current.classifications, VideoClassification::matches)
    val corrections = RestoreTable(current.corrections) { a, b -> a.matchesOrdered(b) }
    val people = RestoreTable(current.personCorrections) { a, b -> a.matchesOrdered(b) }
    val decisions = RestoreTable(current.openLabelDecisions) { a, b -> a.matchesOrdered(b) }
    backup.readSnapshotRows(videos::accept, corrections::accept, people::accept, decisions::accept, checkActive)
    checkActive()
    val tables = listOf(videos, corrections, people, decisions)
    val added = tables.sumOf { it.added }
    val conflicts = tables.sumOf { it.conflicts }
    return ClassificationRestorePlan(
        state = if (added == 0) current else current.updated(
            classifications = videos.merged(),
            corrections = corrections.merged(),
            personCorrections = people.merged(),
            openLabelDecisions = decisions.merged(),
        ),
        videoCount = videos.count,
        correctionCount = corrections.count,
        personCorrectionCount = people.count,
        decisionCount = decisions.count,
        addedCount = added,
        conflictCount = conflicts,
        unchangedCount = tables.sumOf { it.count } - added - conflicts,
    )
}
