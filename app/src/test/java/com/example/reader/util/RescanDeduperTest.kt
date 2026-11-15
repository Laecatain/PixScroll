package com.example.reader.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RescanDeduperTest {

    private var now = 1_000_000L

    private fun newDeduper(ttlMs: Long = 60_000L, maxEntries: Int = 100) =
        RescanDeduper(ttlMs = ttlMs, maxEntries = maxEntries, clock = { now })

    @Test
    fun `first claim returns all paths`() {
        val deduper = newDeduper()

        assertEquals(listOf("/a", "/b"), deduper.claimNew(listOf("/a", "/b")))
    }

    @Test
    fun `same paths are suppressed within ttl`() {
        val deduper = newDeduper()
        deduper.claimNew(listOf("/a"))

        now += 1_000
        assertTrue(deduper.claimNew(listOf("/a")).isEmpty())
    }

    @Test
    fun `paths are allowed again after ttl`() {
        val deduper = newDeduper(ttlMs = 5_000)
        deduper.claimNew(listOf("/a"))

        now += 6_000
        assertEquals(listOf("/a"), deduper.claimNew(listOf("/a")))
    }

    @Test
    fun `limit only claims the returned subset`() {
        val deduper = newDeduper()

        assertEquals(listOf("/a", "/b"), deduper.claimNew(listOf("/a", "/b", "/c"), limit = 2))
        // /c 没被登记，下一批就能提交
        assertEquals(listOf("/c"), deduper.claimNew(listOf("/c")))
    }

    @Test
    fun `entries are trimmed to max size`() {
        val deduper = newDeduper(maxEntries = 2)
        deduper.claimNew(listOf("/a", "/b", "/c"))

        assertEquals(2, deduper.size())
        // 最早的 /a 被淘汰，可以再次提交
        assertEquals(listOf("/a"), deduper.claimNew(listOf("/a")))
    }
}
