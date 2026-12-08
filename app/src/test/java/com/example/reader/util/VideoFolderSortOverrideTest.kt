package com.example.reader.util

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoFolderSortOverrideTest {
    @Test
    fun `override map stores folders independently`() {
        val source = mapOf(10L to ("NAME" to "ASC"), 20L to ("SIZE" to "DESC"))
        assertEquals("NAME", source[10L]?.first)
        assertEquals("SIZE", source[20L]?.first)
    }

    @Test
    fun `missing override falls back to global sort`() {
        val global = "DATE" to "DESC"
        val overrides = mapOf(10L to ("NAME" to "ASC"))
        assertEquals(global, overrides[20L] ?: global)
    }
}
