package com.example.reader.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「文件时间与媒体库记录不一致」的判定：只有一个很宽的容差，避免秒级取整导致反复重扫。
 */
class FileTimeFreshnessTest {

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
}
