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
    val addedCount: Int,
    val conflictCount: Int,
    val unchangedCount: Int,
)

/**
 * Add-only merge. It never replaces, rekeys or removes a local row, so orphan edits,
 * explicit empty person-group overrides and rejected open-label decisions survive.
 * Rows are compared with ordered collection comparison, not Set/Map structural equality.
 */
internal fun planClassificationRestore(
    current: ClassificationState,
    backup: ClassificationState,
): ClassificationRestorePlan {
    var added = 0
    var conflict = 0
    var unchanged = 0

    fun <K, V> add(
        target: LinkedHashMap<K, V>,
        incoming: Map<K, V>,
        same: (local: V, archived: V) -> Boolean,
    ) {
        for ((key, value) in incoming) {
            if (!target.containsKey(key)) {
                target[key] = value
                added++
            } else if (same(target.getValue(key), value)) {
                unchanged++
            } else {
                conflict++
            }
        }
    }

    val classifications = LinkedHashMap(current.classifications)
    val corrections = LinkedHashMap(current.corrections)
    val personCorrections = LinkedHashMap(current.personCorrections)
    val decisions = LinkedHashMap(current.openLabelDecisions)
    add(classifications, backup.classifications) { local, archived -> local.matches(archived) }
    add(corrections, backup.corrections) { local, archived -> local.matchesOrdered(archived) }
    add(personCorrections, backup.personCorrections) { local, archived -> local.matchesOrdered(archived) }
    add(decisions, backup.openLabelDecisions) { local, archived -> local.matchesOrdered(archived) }
    return ClassificationRestorePlan(
        current.updated(
            classifications = classifications,
            corrections = corrections,
            personCorrections = personCorrections,
            openLabelDecisions = decisions,
        ),
        addedCount = added,
        conflictCount = conflict,
        unchangedCount = unchanged,
    )
}
