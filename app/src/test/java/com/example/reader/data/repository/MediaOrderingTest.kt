package com.example.reader.data.repository

import com.example.reader.data.model.MediaItem
import com.example.reader.util.FolderCoverStrategy
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class MediaOrderingTest {
    private val indexed = CoverCandidate(8L, "image/jpeg", "/B.jpg", "B.jpg", 50, 1_800_000_000,
        mediaDateSec(1_600_000_000_999, 1_800_000_000))
    private val added = CoverCandidate(-1L, "image/png", "/a.png", "a.png", 100, 1_700_000_000)
    private val firstVideo = CoverCandidate(3L, "video/mp4", "/first.mp4", "first.mp4", 101, 300)

    @Test fun `capture millis become seconds before comparing to fallback mtime`() {
        assertEquals(1_600_000_000L, indexed.sortTimeSec)
        assertEquals(1_700_000_000L, mediaDateSec(0, 1_700_000_000))
        assertEquals(1_700_000_000L, mediaDateSec(-1, 1_700_000_000))
        assertSame(added, pick(FolderCoverStrategy.LATEST))
        assertSame(indexed, pick(FolderCoverStrategy.EARLIEST))
        assertEquals(1_800_000_000L, pick(FolderCoverStrategy.EARLIEST).dateModified)
    }

    @Test fun `first emission and merge agree for both name directions even with mixed case`() {
        fun item(name: String) = MediaItem(null, name, "image/jpeg", 50, 100, "/$name")
        val a = item("a.jpg")
        val b = item("B.jpg")
        val c = item("C.jpg")
        for (order in SortOrder.entries) {
            val comparator = mediaComparator(SortMode.NAME, order)
            val initial = mutableListOf(c, a).apply { sortWith(comparator) }
            val merged = (initial + b).sortedWith(comparator)
            val expected = if (order == SortOrder.DESC) listOf(a, b, c) else listOf(c, b, a)
            assertEquals(expected.filterNot { it == b }, initial)
            assertEquals(expected, merged)
        }
    }

    @Test fun `supplemental covers compete by independent name size and date with full metadata`() {
        for (mode in SortMode.entries) {
            val smallest = if (mode == SortMode.NAME) added else indexed
            val largest = if (mode == SortMode.NAME) indexed else added
            assertSame(smallest, pick(FolderCoverStrategy.BY_SORT, mode, SortOrder.ASC))
            assertSame(largest, pick(FolderCoverStrategy.BY_SORT, mode, SortOrder.DESC))
        }
    }

    @Test fun `random sampling allows negative IDs and pure video folders keep first video`() {
        val random = object : Random() { override fun nextBits(bitCount: Int) = 0 }
        for (strategy in FolderCoverStrategy.entries) {
            val picker = FolderCoverPicker(strategy, SortMode.NAME, SortOrder.ASC, random)
            assertSame(firstVideo, picker.selectedOr(firstVideo))
            picker.consider(added)
            assertSame(added, picker.selectedOr(firstVideo))
        }
        val picker = FolderCoverPicker(FolderCoverStrategy.RANDOM, SortMode.SIZE, SortOrder.DESC, random)
        picker.consider(indexed)
        picker.consider(added)
        assertSame(added, picker.selectedOr(firstVideo))
    }

    private fun pick(strategy: FolderCoverStrategy, mode: SortMode = SortMode.DATE,
                     order: SortOrder = SortOrder.DESC): CoverCandidate {
        val picker = FolderCoverPicker(strategy, mode, order)
        picker.consider(indexed)
        picker.consider(added)
        return picker.selectedOr(firstVideo)
    }
}
