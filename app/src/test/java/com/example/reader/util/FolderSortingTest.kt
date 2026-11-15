package com.example.reader.util

import com.example.reader.data.model.MediaFolder
import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ADR-007：文件夹时间排序键 = 文件时间索引优先、媒体库时间回退。
 */
class FolderSortingTest {

    @Before
    fun setUp() = FolderTimeIndex.clear()

    @After
    fun tearDown() = FolderTimeIndex.clear()

    private fun folder(path: String, sortTimeSec: Long, name: String = path.substringAfterLast('/')) =
        MediaFolder(
            id = path.hashCode().toLong(),
            folderName = name,
            folderPath = path,
            coverImageUri = null,
            mediaCount = 0,
            sortTimeSec = sortTimeSec
        )

    private fun entry(path: String, maxSec: Long) = FolderTimeEntry(
        path = path,
        maxSec = maxSec,
        minSec = maxSec,
        count = 1,
        folderId = 0L,
        computedAtSec = 0L
    )

    @Test
    fun `falls back to media store time when index is missing`() {
        val folder = folder("/a", sortTimeSec = 100)

        assertEquals(100L, folder.effectiveSortTime())
    }

    @Test
    fun `index time wins over media store time`() {
        val folder = folder("/a", sortTimeSec = 100)
        FolderTimeIndex.replace(entry("/a", maxSec = 500))

        assertEquals(500L, folder.effectiveSortTime())
    }

    @Test
    fun `date desc sorts by effective time`() {
        val older = folder("/a", sortTimeSec = 100)
        val indexed = folder("/b", sortTimeSec = 0)
        FolderTimeIndex.replace(entry("/b", maxSec = 900))

        val sorted = listOf(older, indexed).sortedWith(folderComparator(SortMode.DATE, SortOrder.DESC))

        assertEquals(listOf("/b", "/a"), sorted.map { it.folderPath })
    }

    @Test
    fun `date asc reverses the order`() {
        val older = folder("/a", sortTimeSec = 100)
        val newer = folder("/b", sortTimeSec = 900)

        val sorted = listOf(newer, older).sortedWith(folderComparator(SortMode.DATE, SortOrder.ASC))

        assertEquals(listOf("/a", "/b"), sorted.map { it.folderPath })
    }

    @Test
    fun `index replacement is visible to already built folders`() {
        val folder = folder("/a", sortTimeSec = 100)
        assertEquals(100L, folder.effectiveSortTime())

        // 模拟"打开文件夹后写入了新的文件时间"
        FolderTimeIndex.replace(entry("/a", maxSec = 42))

        assertEquals(42L, folder.effectiveSortTime())
        assertTrue(FolderTimeIndex.revision() > 0)
    }
}
