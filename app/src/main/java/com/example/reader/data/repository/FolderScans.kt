package com.example.reader.data.repository

import com.example.reader.data.model.MediaFolder
import com.example.reader.util.SearchIndex
import com.example.reader.util.SearchableMediaEntry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A MediaStore change detaches the entire generation, including in-flight writers. */
internal class FolderScans {
    class Snapshot {
        @Volatile var folders: List<MediaFolder>? = null
        @Volatile var index = ScanIndex(SearchIndex())
        @Volatile var hidden: Set<Long>? = null
        val hiddenLock = Mutex()
    }

    private val lock = Mutex()
    @Volatile var current = Snapshot()
        private set

    fun invalidate() { current = Snapshot() }

    suspend fun <T> exclusive(block: suspend (Snapshot) -> T): T = lock.withLock {
        currentCoroutineContext().ensureActive()
        val snapshot = current
        val previous = snapshot.index
        try {
            block(snapshot)
        } catch (failure: Throwable) {
            // A cancelled scan must not leave a partially populated live index behind.
            snapshot.index = previous
            throw failure
        }
    }

    suspend fun forSearch(scan: suspend (Snapshot) -> List<MediaFolder>): List<MediaFolder> =
        current.folders ?: exclusive { it.folders ?: scan(it) }
}

/** Publish supplemental files immediately without copying the entire MediaStore index per folder. */
internal class ScanIndex(val base: SearchIndex) {
    private val supplemental = linkedMapOf<Long, SearchableMediaEntry>()

    @Synchronized fun append(entry: SearchableMediaEntry) { supplemental[entry.id] = entry }

    fun search(query: String): List<SearchableMediaEntry>? {
        val extra = synchronized(this) { supplemental.values.toList() }
        if (!base.isBuilt && extra.isEmpty()) return null
        if (extra.isEmpty()) return base.search(query)
        val lower = query.lowercase()
        return base.search(query) + extra.filter { it.nameLower.contains(lower) }
    }

    fun complete(): SearchIndex {
        val extra = synchronized(this) { supplemental.values.toList() }
        if (extra.isEmpty()) return base
        // MediaStore IDs are nonnegative; path-derived IDs always have the sign bit set.
        return SearchIndex().apply { build(base.snapshot() + extra) }
    }
}
