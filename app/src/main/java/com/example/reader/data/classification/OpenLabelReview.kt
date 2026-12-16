package com.example.reader.data.classification

import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface OpenLabelAction {
    class Review(
        val candidate: String,
        val acceptedName: String?,
        val lookup: OpenLabelLookup? = null,
    ) : OpenLabelAction
    class Edit(val label: String, val newName: String?) : OpenLabelAction
    class Reopen(val candidate: String) : OpenLabelAction
    data object Undo : OpenLabelAction
}

/** One dialog, one video. Retain only this video's current and previous rows, never the entire store. */
internal class OpenLabelReview private constructor(
    private val owner: Any,
    private val revision: Long,
    val identity: VideoIdentity,
    state: ClassificationState,
    private val closed: AtomicBoolean,
    private val previous: Set<OpenLabelDecision>?,
    private val removedIndex: Int,
) {
    internal constructor(owner: Any, revision: Long, identity: VideoIdentity, state: ClassificationState) :
        this(owner, revision, identity, state, AtomicBoolean(), null, -1)

    val decisions = state.openLabelDecisions[identity].orEmpty()
    val pending = state.pendingOpenLabelsFor(identity)
    val accepted = state.openLabelsFor(identity)
    private val candidateKeys = state.classifications.getValue(identity.mediaKey).openTags.map { openLabelKey(it.name) }
    val canUndo get() = previous != null && !closed.get()
    val undoRemovesRow get() = previous?.isEmpty() == true
    fun canReopen(decision: OpenLabelDecision) = openLabelKey(decision.candidate) in candidateKeys
    fun close() = closed.set(true)

    fun isCurrent(owner: Any, revision: Long, state: ClassificationState): Boolean =
        this.owner === owner && this.revision == revision && !closed.get() &&
            state.classifications[identity.mediaKey]?.identity == identity &&
            decisions.matchesOrdered(state.openLabelDecisions[identity].orEmpty())

    /** Only the issuing repository can advance this dialog. An undo never creates a redo. */
    fun plan(owner: Any, revision: Long, state: ClassificationState, action: OpenLabelAction):
        Pair<ClassificationState, OpenLabelReview>? {
        if (!isCurrent(owner, revision, state)) return null
        val undo = action == OpenLabelAction.Undo
        val next = when (action) {
            OpenLabelAction.Undo -> {
                val restored = previous ?: return null
                state.withDecisions(identity, restored, removedIndex)
            }
            is OpenLabelAction.Reopen -> {
                val key = openLabelKey(normalizeOpenLabel(action.candidate) ?: return null)
                val decision = decisions.singleOrNull { openLabelKey(it.candidate) == key } ?: return null
                if (!canReopen(decision)) return null
                state.withDecisions(identity, immutableSet(decisions - decision))
            }
            is OpenLabelAction.Edit -> state.reviewedLabel(identity, action.label, action.newName, true)
            is OpenLabelAction.Review -> state.reviewedLabel(identity, action.candidate, action.acceptedName, false)
        } ?: return null
        val after = next.openLabelDecisions[identity].orEmpty()
        if (decisions.matchesOrdered(after)) return state to this
        val index = if (!undo && after.isEmpty()) state.openLabelDecisions.keys.indexOf(identity) else -1
        return next to OpenLabelReview(owner, revision + 1, identity, next, closed, if (undo) null else decisions, index)
    }
}

private fun ClassificationState.withDecisions(
    id: VideoIdentity,
    values: Set<OpenLabelDecision>,
    removedIndex: Int = -1,
): ClassificationState {
    val rows = openLabelDecisions
    val updated = when {
        values.isEmpty() -> rows - id
        removedIndex < 0 -> rows + (id to values)
        else -> {
            // Reinsert a deleted row at its original position, including the last slot.
            check(id !in rows && removedIndex <= rows.size)
            val restored = linkedMapOf<VideoIdentity, Set<OpenLabelDecision>>()
            for ((key, row) in rows) {
                if (restored.size == removedIndex) restored[id] = values
                restored[key] = row
            }
            if (removedIndex == rows.size) restored[id] = values
            restored
        }
    }
    return updated(openLabelDecisions = updated)
}

/** Keep pending candidate and accepted-name edits separate even when the same text appears in both. */
internal fun ClassificationState.reviewedLabel(
    identity: VideoIdentity, candidate: String, acceptedName: String?, acceptedOnly: Boolean,
): ClassificationState? {
    val key = openLabelKey(normalizeOpenLabel(candidate) ?: return null)
    val normalized = acceptedName?.let { normalizeOpenLabel(it) ?: return null }
    val prior = openLabelDecisions[identity].orEmpty()
    val edits = if (!acceptedOnly) {
        val pending = pendingOpenLabelsFor(identity).firstOrNull { openLabelKey(it) == key } ?: return null
        if (prior.size >= MAX_OPEN_LABEL_DECISIONS) throw ClassificationCapacityException(ClassificationLimit.DECISIONS)
        prior + OpenLabelDecision(pending, normalized)
    } else {
        fun matches(edit: OpenLabelDecision) = edit.acceptedName?.let(::openLabelKey) == key
        if (prior.none(::matches)) return null
        prior.map { if (matches(it)) it.copy(acceptedName = normalized) else it }
    }
    return withDecisions(identity, immutableSet(edits))
}
