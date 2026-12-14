package com.example.reader.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaVisibilityTest {
    @Test
    fun `visibility filters only reference supported columns`() {
        assertEquals("", mediaVisibilityClause(28))
        assertEquals(" AND is_pending = 0", mediaVisibilityClause(29))
        val both = " AND is_pending = 0 AND is_trashed = 0"
        assertEquals(both, mediaVisibilityClause(30))
        assertEquals(both, mediaVisibilityClause(34))
    }
}
