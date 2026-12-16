package com.example.reader.data.classification

/** Rebuild after any permission/inventory change. Input batches must already be verified by the caller. */
internal class PrototypeVisibility(batches: Sequence<Collection<VideoIdentity>>) {
    val token = Any() // Continuations must not retain the complete O(visible identities) index.
    private val identities = HashSet<VideoIdentity>().apply {
        for (batch in batches) addAll(batch)
    }
    operator fun contains(identity: VideoIdentity) = identity in identities
    fun isEmpty() = identities.isEmpty()
}

internal data class PrototypeFilter(
    val labels: Set<ClassificationLabel> = emptySet(),
    val openLabels: Set<String> = emptySet(),
    val group: PersonGroup? = null,
    val query: String = "",
)

internal class PrototypeContinuation(
    private val owner: Any,
    private val generation: Long,
    private val visibility: Any,
    private val filter: PrototypeFilter,
    private val position: Long,
) {
    fun resume(store: Any, current: Long, visible: PrototypeVisibility, requested: PrototypeFilter): Long {
        require(store === owner && generation == current && visibility === visible.token && filter == requested) {
            "Stale classification page; restart paging"
        }
        return position
    }
}

internal class PrototypePage(val items: List<VideoIdentity>, val next: PrototypeContinuation?)
internal class PrototypeCandidate(val position: Long, val identity: VideoIdentity)

private val template by lazy {
    checkNotNull(PrototypePage::class.java.classLoader?.getResourceAsStream("classification/page.sql"))
        .bufferedReader().use { it.readText() }
}

/** Android selectionArgs are strings, including counts (cast in SQL). Expand only placeholders. */
internal class PrototypePageQuery(filter: PrototypeFilter) {
    private val fixed = filter.labels.map { it.id }
    private val open = filter.openLabels.map(::openLabelKey).distinct()
    val impossible = open.size > MAX_OPEN_LABEL_DECISIONS
    private fun slots(values: List<String>) = values.joinToString(",") { "?" }.ifEmpty { "NULL" }
    val sql by lazy { template.replace("/*fixed*/NULL", slots(fixed)).replace("/*open*/NULL", slots(open)) }
    private val scope = filter.group?.reportId?.toString().orEmpty()
    private val localId = filter.group?.localId.orEmpty()

    fun args(after: Long, limit: Int) = buildList {
        add(after.toString())
        for (values in listOf(fixed, open)) {
            add(values.size.toString())
            addAll(values)
            add(values.size.toString())
        }
        addAll(listOf(scope, scope, localId, scope, localId))
        add(limit.toString())
    }.toTypedArray()
}

internal fun prototypePage(
    owner: Any, generation: Long, visible: PrototypeVisibility, filter: PrototypeFilter,
    after: PrototypeContinuation?, size: Int,
    fetch: (PrototypePageQuery, Long, Int) -> List<PrototypeCandidate>,
): PrototypePage {
    require(size in 1..200)
    val snapshot = filter.copy(labels = immutableSet(filter.labels), openLabels = immutableSet(filter.openLabels))
    var position = after?.resume(owner, generation, visible, snapshot) ?: -1L
    val query = PrototypePageQuery(snapshot)
    if (visible.isEmpty() || query.impossible) return PrototypePage(emptyList(), null)
    val name = snapshot.query.trim()
    val items = ArrayList<VideoIdentity>(size)
    var limit = size + 1
    while (true) {
        val batch = fetch(query, position, limit)
        for (row in batch) {
            check(row.position > position)
            if (row.identity in visible && row.identity.stamp.name.contains(name, ignoreCase = true)) {
                // Resume just before the extra match, even across long runs of invisible rows.
                if (items.size == size) return PrototypePage(items,
                    PrototypeContinuation(owner, generation, visible.token, snapshot, position))
                items += row.identity
            }
            position = row.position
        }
        if (batch.size < limit) return PrototypePage(items, null)
        limit = 201 // Keep sparse searches batched even for one-item pages.
    }
}
