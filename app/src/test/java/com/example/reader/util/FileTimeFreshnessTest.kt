package com.example.reader.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「文件时间与媒体库记录不一致」的判定。
 */
class FileTimeFreshnessTest {

    private fun info(path: String, mtimeSec: Long) =
        MediaFileInfo(path = path, name = path.substringAfterLast('/'), extension = "jpg", size = 1, modifiedSec = mtimeSec)

    @Test
    fun `equal timestamps are fresh`() {
        assertFalse(isFileTimeStale(1_000L, 1_000L))
    }

    @Test
    fun `small rounding difference is still fresh`() {
        assertFalse(isFileTimeStale(1_000L, 1_002L))
        assertFalse(isFileTimeStale(1_000L, 998L))
    }

    @Test
    fun `newer file time is stale`() {
        assertTrue(isFileTimeStale(1_000L, 1_100L))
    }

    @Test
    fun `older file time is stale`() {
        assertTrue(isFileTimeStale(1_000L, 900L))
    }

    @Test
    fun `unknown timestamps are not treated as stale`() {
        assertFalse(isFileTimeStale(0L, 1_000L))
        assertFalse(isFileTimeStale(1_000L, 0L))
        assertFalse(isFileTimeStale(-1L, -1L))
    }

    @Test
    fun `find stale paths only returns mismatched files`() {
        val files = listOf(
            info("/a.jpg", 1_000),
            info("/b.jpg", 5_000),
            info("/c.jpg", 2_000)
        )
        val db = mapOf("/a.jpg" to 1_000L, "/b.jpg" to 2_000L)

        // /a 一致；/b 差 3000 秒；/c 不在媒体库里 → 不算
        assertEquals(listOf("/b.jpg"), findStaleTimePaths(db, files))
    }

    @Test
    fun `empty db map yields no stale paths`() {
        val files = listOf(info("/a.jpg", 1_000))
        assertTrue(findStaleTimePaths(emptyMap(), files).isEmpty())
    }
}
