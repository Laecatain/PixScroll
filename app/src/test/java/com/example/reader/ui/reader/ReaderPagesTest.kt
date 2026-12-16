package com.example.reader.ui.reader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPagesTest {
    @Test fun `unindexed target does not flash the photo at the same index`() = runTest {
        val shown = mutableListOf<String>()
        flow {
            emit(listOf("A", "C"))
            assertTrue(shown.isEmpty())
            emit(listOf("A", "B", "C"))
        }.collectReaderPages("B", { it }, { 1 }, { emptyList() }) { items, index -> shown += items[index] }
        assertEquals(listOf("B"), shown)
    }

    @Test fun `target overrides grid index immediately then follows the user through merge`() = runTest {
        var index = 0
        var items = emptyList<String>()
        flow {
            emit(listOf("A", "C"))
            assertEquals(1, index)
            index = 0 // User scrolls away from C before the supplemental files arrive.
            emit(listOf("B", "A", "C"))
        }.collectReaderPages("C", { it }, { index }, { items }) { next, position ->
            items = next
            index = position
        }
        assertEquals("A", items[index])
    }

    @Test fun `missing target falls back once using the last list and a safe index`() = runTest {
        val shown = mutableListOf<Int>()
        flowOf(emptyList(), listOf("A", "B")).collectReaderPages("gone", { it }, { 8 }, { emptyList() }) { _, i -> shown += i }
        assertEquals(listOf(1), shown)
    }

    @Test fun `cancelled scan never publishes a fallback`() = runTest {
        try {
            flow {
                emit(listOf("A"))
                throw CancellationException("superseded")
            }.collectReaderPages("B", { it }, { 0 }, { emptyList() }) { _, _ -> error("stale page") }
            error("expected cancellation")
        } catch (e: CancellationException) {
            assertEquals("superseded", e.message)
        }
    }
}
