package com.example.reader.data.classification

import java.util.concurrent.atomic.AtomicBoolean

internal class OpenLabelReference(val name: String, val count: Int)

/** Null lookup means stale review. A valid lookup may have no consensus. Keep the inventory only
 * while a suggestion can be used. The dialog drops it on media changes, cancellation or dismissal. */
internal class OpenLabelLookup(
    private val review: OpenLabelReview,
    private val candidate: String,
    val reference: OpenLabelReference?,
    inventory: List<InventoryRow>,
) {
    private val rows = if (reference == null) null else inventory.toList()
    private val invalidated = AtomicBoolean()
    val valid get() = !invalidated.get()
    fun invalidate() = invalidated.set(true)

    fun matches(current: OpenLabelReview, action: OpenLabelAction.Review, latest: List<InventoryRow>): Boolean {
        if (!valid || current !== review || action.candidate != candidate || reference == null ||
            action.acceptedName != reference.name || rows == null || rows.size != latest.size
        ) return false
        if (rows == latest) return true
        // MediaStore does not promise row order. Compare multiplicities, not just distinct URIs.
        val remaining = rows.groupingBy { it }.eachCount().toMutableMap()
        for (row in latest) {
            val count = remaining[row] ?: return false
            if (count == 1) remaining.remove(row) else remaining[row] = count - 1
        }
        return remaining.isEmpty()
    }
}

/** Read-only, local evidence for one pending candidate. No transitive or reverse aliases. */
internal fun ClassificationState.openLabelReference(
    identity: VideoIdentity,
    candidate: String,
    inventory: List<InventoryRow>,
    checkActive: () -> Unit = {},
): OpenLabelReference? {
    val key = openLabelKey(normalizeOpenLabel(candidate) ?: return null)
    if (pendingOpenLabelsFor(identity).none { openLabelKey(it) == key }) return null

    // Count before selecting any evidence. A duplicate key or stamp invalidates all its owners,
    // including when the other row has no classification or no usable URI.
    val keys = hashMapOf<String, Int>()
    val stamps = hashMapOf<VideoStamp, Int>()
    var visible = false
    inventory.forEachIndexed { index, row ->
        if (index % 128 == 0) checkActive()
        row.mediaKey?.let { keys[it] = (keys[it] ?: 0) + 1 }
        if (row.isVideo) stamps[row.stamp] = (stamps[row.stamp] ?: 0) + 1
        if (row.mediaKey == identity.mediaKey && row.identity() == identity) visible = true
    }
    if (!visible || keys[identity.mediaKey] != 1) return null

    // Only evidence still present in the live import counts. Never resolve missing URIs by stamp.
    fun decision(row: InventoryRow, source: String): OpenLabelDecision? {
        val uri = row.mediaKey ?: return null
        if (uri == identity.mediaKey || row.stamp == identity.stamp || keys[uri] != 1 || stamps[row.stamp] != 1) return null
        val video = classifications[uri] ?: return null
        val decisions = openLabelDecisions[video.identity] ?: return null
        if (video.openTags.none { openLabelKey(it.name) == source }) return null
        if (row.identity() != video.identity) return null
        return decisions.singleOrNull { openLabelKey(it.candidate) == source }
    }

    var name: String? = null
    var count = 0
    inventory.forEachIndexed { index, row ->
        if (index % 128 == 0) checkActive()
        val edit = decision(row, key) ?: return@forEachIndexed
        val target = edit.acceptedName ?: return null
        if (openLabelKey(target) == key || (name != null && name != target)) return null
        name = target
        count++
    }
    val target = name ?: return null
    if (count < 2) return null
    val targetKey = openLabelKey(target)
    if (classifications.getValue(identity.mediaKey).openTags.any { openLabelKey(it.name) == targetKey } ||
        openLabelDecisions[identity].orEmpty().any {
            openLabelKey(it.candidate) == targetKey || it.acceptedName?.let(::openLabelKey) == targetKey
        }
    ) return null

    // A second pass avoids retaining a dictionary of all unrelated names. Stop at the first chain.
    inventory.forEachIndexed { index, row ->
        if (index % 128 == 0) checkActive()
        val other = decision(row, targetKey)?.acceptedName ?: return@forEachIndexed
        if (openLabelKey(other) != targetKey) return null
    }
    return OpenLabelReference(target, count)
}
