package com.example.reader.data.classification

import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface FixedLabelAction {
    data class Add(val label: ClassificationLabel) : FixedLabelAction
    data class Remove(val label: ClassificationLabel) : FixedLabelAction
    data class Exclude(val label: ClassificationLabel) : FixedLabelAction
    data class Restore(val label: ClassificationLabel) : FixedLabelAction
    data object Undo : FixedLabelAction
}

/** Each revision shares the dialog's close flag. Only this video's rows are retained. */
internal class FixedLabelReview private constructor(
    private val owner: Any,
    private val revision: Long,
    val identity: VideoIdentity,
    state: ClassificationState,
    private val closed: AtomicBoolean,
    private val previous: Replacement?,
) {
    internal constructor(owner: Any, revision: Long, identity: VideoIdentity, state: ClassificationState) :
        this(owner, revision, identity, state, AtomicBoolean(), null)

    private val row = state.corrections[identity]
    val imported = immutableSet(state.classifications.getValue(identity.mediaKey).labels)
    val added = row?.added.orEmpty()
    val excluded = row?.excluded.orEmpty()
    val effective = row?.effective(imported) ?: imported
    val availableToAdd = availableManualForms(imported, added)
    val requiresUpgrade = state.schemaVersion == 1
    val canUndo get() = previous != null && !closed.get()
    fun close() = closed.set(true)

    fun isCurrent(owner: Any, revision: Long, state: ClassificationState): Boolean {
        if (this.owner !== owner || this.revision != revision || closed.get()) return false
        val current = state.classifications[identity.mediaKey] ?: return false
        return current.identity == identity && imported.matchesOrdered(current.labels) &&
            row == state.corrections[identity]
    }

    // A null row is a valid deletion, distinct from a null (invalid) action.
    private class Replacement(val row: FixedLabelCorrection?, val index: Int = -1)

    fun removesRow(action: FixedLabelAction): Boolean =
        !closed.get() && replacement(action)?.let { it.row == null } == true

    private fun replacement(action: FixedLabelAction): Replacement? {
        val changed = when (action) {
            FixedLabelAction.Undo -> return previous
            is FixedLabelAction.Add -> {
                if (action.label !in availableToAdd) return null
                FixedLabelCorrection(excluded - action.label, added + action.label)
            }
            is FixedLabelAction.Remove -> {
                if (action.label !in added) return null
                FixedLabelCorrection(excluded, added - action.label)
            }
            is FixedLabelAction.Exclude -> {
                if (action.label !in imported || action.label in excluded) return null
                FixedLabelCorrection(excluded + action.label, added - action.label)
            }
            is FixedLabelAction.Restore -> {
                if (action.label !in excluded) return null
                FixedLabelCorrection(excluded - action.label, added)
            }
        }
        return Replacement(changed.takeIf { it.excluded.isNotEmpty() || it.added.isNotEmpty() })
    }

    fun plan(
        owner: Any, revision: Long, state: ClassificationState, action: FixedLabelAction, confirmUpgrade: Boolean,
    ): Pair<ClassificationState, FixedLabelReview>? {
        if (!isCurrent(owner, revision, state)) return null
        if (action is FixedLabelAction.Add && requiresUpgrade && !confirmUpgrade) return null
        val change = replacement(action) ?: return null
        val next = state.updated(corrections = change.applyTo(state.corrections))
        val undo = if (action == FixedLabelAction.Undo) null else {
            val index = if (change.row == null) state.corrections.keys.indexOf(identity) else -1
            Replacement(row, index)
        }
        return next to FixedLabelReview(owner, revision + 1, identity, next, closed, undo)
    }

    private fun Replacement.applyTo(
        rows: Map<VideoIdentity, FixedLabelCorrection>,
    ): Map<VideoIdentity, FixedLabelCorrection> {
        val value = this.row ?: return rows - identity
        if (index < 0) return rows + (identity to value)
        // Undo a deletion at its original map position, including the final slot.
        check(identity !in rows && index <= rows.size)
        val restored = linkedMapOf<VideoIdentity, FixedLabelCorrection>()
        for ((key, existing) in rows) {
            if (restored.size == index) restored[identity] = value
            restored[key] = existing
        }
        if (index == rows.size) restored[identity] = value
        return restored
    }
}
