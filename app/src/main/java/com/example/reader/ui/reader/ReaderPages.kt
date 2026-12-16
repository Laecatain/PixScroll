package com.example.reader.ui.reader

import kotlinx.coroutines.flow.Flow

/** The repository emits a finite MediaStore list followed by an optional filesystem merge. */
internal suspend fun <T> Flow<List<T>>.collectReaderPages(
    openingTarget: String?,
    key: (T) -> String?,
    currentIndex: () -> Int,
    currentItems: () -> List<T>,
    publish: (List<T>, Int) -> Unit,
) {
    var pending = openingTarget
    var fallback: List<T>? = null
    collect { items ->
        val index = currentIndex()
        val wanted = pending ?: currentItems().getOrNull(index)?.let(key)
        val found = when {
            wanted == null -> -1
            items.getOrNull(index)?.let(key) == wanted -> index
            else -> items.indexOfFirst { key(it) == wanted }
        }
        if (pending != null && found < 0) {
            // Do not briefly display another photo or let its scroll callbacks replace the target.
            fallback = items
            return@collect
        }
        pending = null
        fallback = null
        publish(items, if (found >= 0) found else index.coerceIn(0, items.lastIndex.coerceAtLeast(0)))
    }
    // Only normal completion can establish that a target disappeared between tap and open.
    fallback?.let { publish(it, currentIndex().coerceIn(0, it.lastIndex.coerceAtLeast(0))) }
}
