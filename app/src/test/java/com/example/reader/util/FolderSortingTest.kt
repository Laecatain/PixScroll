package com.example.reader.util

import com.example.reader.data.model.MediaFolder
import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 首页文件夹排序必须与旧版一致：只用媒体库时间（max(拍摄时间, 修改时间)）。
 */
class FolderSortingTest {

    private fun folder(path: String, sortTimeSec: Long, name: String = path.substringAfterLast('/')) =
        MediaFolder(
            id = path.hashCode().toLong(),
            folderName = name,
            folderPath = path,
            coverImageUri = null,
            mediaCount = 0,
            sortTimeSec = sortTimeSec
        )

    @Test
    fun `uses media store time`() {
        assertEquals(100L, folder("/a", sortTimeSec = 100).effectiveSortTime())
    }

    @Test
    fun `date desc sorts by media store time`() {
        val older = folder("/a", sortTimeSec = 100)
        val newer = folder("/b", sortTimeSec = 900)

        val sorted = listOf(older, newer).sortedWith(folderComparator(SortMode.DATE, SortOrder.DESC))

        assertEquals(listOf("/b", "/a"), sorted.map { it.folderPath })
    }

    @Test
    fun `date asc reverses the order`() {
        val older = folder("/a", sortTimeSec = 100)
        val newer = folder("/b", sortTimeSec = 900)

        val sorted = listOf(newer, older).sortedWith(folderComparator(SortMode.DATE, SortOrder.ASC))

        assertEquals(listOf("/a", "/b"), sorted.map { it.folderPath })
    }
}
