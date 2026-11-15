package com.example.reader.util

import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 排序方向文案必须与**实际结果**一致（NAME 模式与 DESC/ASC 的直觉相反）。
 */
class SortLabelsTest {

    @Test
    fun `name desc means A to Z`() {
        assertEquals("A→Z ↑", sortOrderLabel(SortMode.NAME, SortOrder.DESC))
    }

    @Test
    fun `name asc means Z to A`() {
        assertEquals("Z→A ↓", sortOrderLabel(SortMode.NAME, SortOrder.ASC))
    }

    @Test
    fun `date desc stays descending`() {
        assertEquals("降序 ↓", sortOrderLabel(SortMode.DATE, SortOrder.DESC))
        assertEquals("升序 ↑", sortOrderLabel(SortMode.DATE, SortOrder.ASC))
    }

    @Test
    fun `size desc stays descending`() {
        assertEquals("降序 ↓", sortOrderLabel(SortMode.SIZE, SortOrder.DESC))
        assertEquals("升序 ↑", sortOrderLabel(SortMode.SIZE, SortOrder.ASC))
    }
}
