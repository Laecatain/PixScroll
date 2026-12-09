package com.example.reader.data.classification

internal enum class ImportStatus { MATCHED, UNMATCHED, CONFLICT, DUPLICATE }

internal data class ImportPlan(
    val matched: Map<String, VideoClassification>,
    val statuses: List<ImportStatus>,
) {
    val unmatchedCount: Int = statuses.count { it == ImportStatus.UNMATCHED }
    val conflictCount: Int = statuses.count { it == ImportStatus.CONFLICT }
    val duplicateCount: Int = statuses.count { it == ImportStatus.DUPLICATE }
}

internal class InventoryIndex(inventory: List<InventoryRow>) {
    private val keys = inventory.filter { it.mediaKey != null }.groupBy { it.mediaKey }
    // Keyless rows count toward ambiguity, even though we cannot attach a classification to one.
    private val stamps = inventory.filter { it.isVideo && it.stamp.isVerifiable() }.groupBy { it.stamp }

    sealed interface Match {
        data class Found(val identity: VideoIdentity) : Match
        data object Unmatched : Match
        data object Conflict : Match
    }

    fun resolve(key: String?, stamp: VideoStamp): Match {
        val keyHits = keys[key].orEmpty()
        if (keyHits.isNotEmpty()) {
            val identity = keyHits.singleOrNull()?.identity()
            return if (identity != null && identity.stamp == stamp) Match.Found(identity) else Match.Conflict
        }
        if (!stamp.isVerifiable()) return Match.Conflict
        val stampHits = stamps[stamp].orEmpty()
        if (stampHits.isEmpty()) return Match.Unmatched
        val identity = stampHits.singleOrNull()?.identity() ?: return Match.Conflict
        return if (keys[identity.mediaKey]?.size == 1) Match.Found(identity) else Match.Conflict
    }
}

internal fun planImport(report: ClassificationReport, index: InventoryIndex): ImportPlan {
    val repeatedKeys = report.rows.mapNotNull { it.mediaKey }.groupingBy { it }.eachCount().filterValues { it > 1 }
    val resolutions = report.rows.map { index.resolve(it.mediaKey, it.stamp) }
    val targetCounts = resolutions.filterIsInstance<InventoryIndex.Match.Found>()
        .groupingBy { it.identity }.eachCount()
    val matched = linkedMapOf<String, VideoClassification>()
    val statuses = ArrayList<ImportStatus>(report.rows.size)
    for ((i, row) in report.rows.withIndex()) {
        val resolution = resolutions[i]
        if (row.mediaKey in repeatedKeys ||
            (resolution is InventoryIndex.Match.Found && targetCounts.getValue(resolution.identity) > 1)
        ) {
            statuses += ImportStatus.DUPLICATE
            continue
        }
        statuses += when (resolution) {
            is InventoryIndex.Match.Found -> {
                val scope = report.personScope
                val groups = if (scope == null) emptySet() else immutableSet(row.groupIds.map { PersonGroup(scope, it) })
                matched[resolution.identity.mediaKey] = VideoClassification(resolution.identity, row.labels, groups)
                ImportStatus.MATCHED
            }
            InventoryIndex.Match.Conflict -> ImportStatus.CONFLICT
            InventoryIndex.Match.Unmatched -> ImportStatus.UNMATCHED
        }
    }
    return ImportPlan(matched, statuses)
}

/** Re-key corrections only when there is a single proven current target and a single original owner. */
internal fun rekeyCorrections(
    corrections: Map<VideoIdentity, Set<ClassificationLabel>>,
    index: InventoryIndex,
): Map<VideoIdentity, Set<ClassificationLabel>> {
    val candidates = corrections.keys.mapNotNull { previous ->
        val match = index.resolve(previous.mediaKey, previous.stamp) as? InventoryIndex.Match.Found
        match?.let { previous to it.identity }
    }
    val byTarget = candidates.groupBy { it.second }
    val updated = corrections.toMutableMap()
    for ((target, claims) in byTarget) {
        val previous = claims.singleOrNull()?.first ?: continue
        if (previous != target && target !in updated) {
            updated[target] = updated.remove(previous) ?: continue
        }
    }
    return updated
}
