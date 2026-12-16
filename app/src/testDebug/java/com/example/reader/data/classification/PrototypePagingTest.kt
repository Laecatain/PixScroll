package com.example.reader.data.classification

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Simulated bounded SQL batches; tools/test_classification_paging.py exercises the actual SQL. */
class PrototypePagingTest {
    private val owner = Any()
    private val rows = (0..1000).map { i ->
        val name = if (i % 2 == 0) "Ä%_$i.mp4" else "Äxyz$i.mp4"
        VideoIdentity("test:$i", VideoStamp(name, "/test/$name", 5_000_000_000L, 10))
    }
    private val visible = PrototypeVisibility(rows.asSequence().chunked(13))
    private var calls = 0

    private fun page(
        after: PrototypeContinuation? = null, size: Int = 100, inventory: PrototypeVisibility = visible,
        filter: PrototypeFilter = PrototypeFilter(), store: Any = owner, generation: Long = 1,
    ) = prototypePage(store, generation, inventory, filter, after, size) { _, position, limit ->
        calls++
        assertTrue(limit in 1..201)
        rows.asSequence().mapIndexed { i, identity -> PrototypeCandidate(i * 7_000_000L, identity) }
            .filter { it.position > position }.take(limit).toList()
    }

    @Test fun boundedKeysetAcrossGapsAndChangingPageSizes() {
        val actual = mutableListOf<VideoIdentity>()
        var next: PrototypeContinuation? = null
        do {
            val result = page(next, if (next == null) 1 else 200)
            actual += result.items
            next = result.next
        } while (next != null)
        assertEquals(rows, actual)
        assertEquals(6, calls)
        for (size in listOf(0, -1, 201, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { page(size = size) }
        }
    }

    @Test fun sparseLiteralUnicodeAndFullIdentityVisibility() {
        val verified = mutableListOf(rows[0], rows[1], rows[600], rows[1000])
        val stale = rows[2]
        verified += stale.copy(stamp = stale.stamp.copy(size = 1))
        verified += stale.copy(mediaKey = "other")
        val index = PrototypeVisibility(sequenceOf(verified, verified))
        verified.clear()
        val filter = PrototypeFilter(query = " ä%_ ")
        val first = page(size = 2, inventory = index, filter = filter)
        assertEquals(listOf(rows[0], rows[600]), first.items)
        val last = page(checkNotNull(first.next), 2, index, filter)
        assertEquals(listOf(rows[1000]), last.items)
        assertNull(last.next)
        assertTrue(calls < 10)
    }

    @Test fun staleContinuationsRejectBeforeFetching() {
        val labels = mutableSetOf(ClassificationLabel.HD)
        val filter = PrototypeFilter(labels, setOf("Peak"))
        val next = checkNotNull(page(filter = filter).next)
        labels.clear()
        val original = filter.copy(labels = setOf(ClassificationLabel.HD))
        for (changed in listOf(filter, original.copy(query = "x"), original.copy(openLabels = emptySet()),
            original.copy(group = PersonGroup.local()))) {
            assertThrows(IllegalArgumentException::class.java) { page(next, filter = changed) }
        }
        assertThrows(IllegalArgumentException::class.java) { page(next, filter = original, store = Any()) }
        assertThrows(IllegalArgumentException::class.java) { page(next, filter = original, generation = 2) }
        assertThrows(IllegalArgumentException::class.java) {
            page(next, inventory = PrototypeVisibility(emptySequence()), filter = original)
        }
        assertEquals(1, calls)
        assertEquals(rows[100], page(next, filter = original).items.first())
    }

    @Test fun emptyOrImpossibleNeedsNoSql() {
        assertTrue(page(inventory = PrototypeVisibility(emptySequence())).items.isEmpty())
        val labels = (0..MAX_OPEN_LABEL_DECISIONS).map { "X$it" }.toSet()
        assertNull(page(filter = PrototypeFilter(openLabels = labels)).next)
        assertEquals(0, calls)
    }

    @Test fun stringBindingsUseDistinctRootKeysAndFullGroup() {
        val group = PersonGroup(UUID(1, 2), PersonGroup.LOCAL_GROUP)
        val scope = group.reportId.toString()
        val filter = PrototypeFilter(setOf(ClassificationLabel.HD), setOf("Peak", "peak", "山"), group)
        val args = PrototypePageQuery(filter).args(5_000_000_000L, 101)
        assertEquals(listOf("5000000000", "1", "HD", "1", "2", "peak", "山", "2", scope, scope,
            group.localId, scope, group.localId, "101"), args.toList())
    }
}
