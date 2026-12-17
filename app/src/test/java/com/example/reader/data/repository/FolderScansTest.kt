package com.example.reader.data.repository

import com.example.reader.util.SearchIndex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FolderScansTest {
    @Test fun `search waits for an active scan and reuses even an empty result`() = runTest {
        val scans = FolderScans()
        val finish = CompletableDeferred<Unit>()
        val scan = launch(start = CoroutineStart.UNDISPATCHED) {
            scans.exclusive {
                finish.await()
                it.folders = emptyList()
            }
        }
        val search = async(start = CoroutineStart.UNDISPATCHED) {
            scans.forSearch { error("duplicate scan") }
        }
        assertFalse(search.isCompleted)
        finish.complete(Unit)
        scan.join()
        assertTrue(search.await().isEmpty())
    }

    @Test fun `cancel rolls back partial index and releases waiters`() = runTest {
        val scans = FolderScans()
        val stable = scans.current.index
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            scans.exclusive {
                it.index = ScanIndex(SearchIndex())
                awaitCancellation()
            }
        }
        job.cancelAndJoin()
        scans.forSearch { assertSame(stable, it.index); emptyList() }
        Unit
    }

    @Test fun `invalidation isolates late writes from a new generation`() = runTest {
        val scans = FolderScans()
        scans.exclusive { old ->
            scans.invalidate()
            old.folders = emptyList()
            old.hidden = setOf(9L)
        }
        assertNull(scans.current.folders)
        assertNull(scans.current.hidden)
    }

    @Test fun `supplements are searchable immediately and merged once in insertion order`() {
        val builder = SearchIndex.Builder()
        builder.add(1, "cat.jpg", 1, "image/jpeg", 10, 1, "/cat.jpg", 0, 1, 1)
        val item = builder.build().single()
        val scan = ScanIndex(SearchIndex().apply { build(listOf(item)) })
        val extra = item.copy(id = -1)
        scan.append(extra)
        assertEquals(listOf(item, extra), scan.search("CAT"))
        scan.append(extra.copy(id = -2))
        scan.append(extra.copy(size = 20))
        assertEquals(1, scan.base.size)
        assertEquals(listOf(item, extra.copy(size = 20), extra.copy(id = -2)), scan.complete().snapshot())
    }
}
