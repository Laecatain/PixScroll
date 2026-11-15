package com.example.reader.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * ADR-007 §10.1：FolderTimeIndex 的编码、解码、覆盖语义与容错。
 */
class FolderTimeIndexTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() = FolderTimeIndex.clear()

    @After
    fun tearDown() = FolderTimeIndex.clear()

    private fun entry(
        path: String,
        maxSec: Long,
        minSec: Long = maxSec,
        count: Int = 1,
        folderId: Long = 7L,
        computedAtSec: Long = 99L
    ) = FolderTimeEntry(path, maxSec, minSec, count, folderId, computedAtSec)

    @Test
    fun `missing file yields empty index`() {
        val dir = tmp.newFolder()
        assertTrue(FolderTimeIndex.load(dir).isEmpty())
        assertNull(FolderTimeIndex.peek("/a"))
        assertEquals(0L, FolderTimeIndex.rebuiltAt())
    }

    @Test
    fun `round trips entries through disk`() {
        val dir = tmp.newFolder()
        FolderTimeIndex.replaceAll(
            listOf(
                entry("/a", maxSec = 1000, minSec = 500, count = 3, folderId = 11, computedAtSec = 900),
                entry("/b", maxSec = 2000, minSec = 2000, count = 1, folderId = 12, computedAtSec = 901)
            ),
            rebuiltAtSec = 12345L
        )
        assertTrue(FolderTimeIndex.flush(dir))

        FolderTimeIndex.clear()
        val loaded = FolderTimeIndex.load(dir)

        assertEquals(2, loaded.size)
        val a = loaded.getValue("/a")
        assertEquals(1000L, a.maxSec)
        assertEquals(500L, a.minSec)
        assertEquals(3, a.count)
        assertEquals(11L, a.folderId)
        assertEquals(900L, a.computedAtSec)
        assertEquals(12345L, FolderTimeIndex.rebuiltAt())
        assertEquals(2000L, FolderTimeIndex.peek("/b")?.maxSec)
    }

    @Test
    fun `escapes quotes backslashes and commas in path`() {
        val dir = tmp.newFolder()
        val weird = "/a b/\"quote\"/back\\slash,comma"
        FolderTimeIndex.replace(entry(weird, maxSec = 42))
        assertTrue(FolderTimeIndex.flush(dir))

        FolderTimeIndex.clear()
        FolderTimeIndex.load(dir)

        assertEquals(42L, FolderTimeIndex.peek(weird)?.maxSec)
    }

    @Test
    fun `corrupt file yields empty index`() {
        val dir = tmp.newFolder()
        File(dir, FolderTimeIndex.FILE_NAME).writeText("not a valid index")

        assertTrue(FolderTimeIndex.load(dir).isEmpty())
        assertNull(FolderTimeIndex.peek("/a"))
    }

    @Test
    fun `truncated json yields empty index`() {
        val dir = tmp.newFolder()
        File(dir, FolderTimeIndex.FILE_NAME).writeText("1|0\n[[\"/a\",1,1,1,1,1")

        assertTrue(FolderTimeIndex.load(dir).isEmpty())
    }

    @Test
    fun `version mismatch yields empty index`() {
        val dir = tmp.newFolder()
        File(dir, FolderTimeIndex.FILE_NAME).writeText("2|0\n[]")

        assertTrue(FolderTimeIndex.load(dir).isEmpty())
    }

    @Test
    fun `replace overwrites even when values decrease`() {
        FolderTimeIndex.replace(entry("/a", maxSec = 1000, minSec = 100))
        FolderTimeIndex.replace(entry("/a", maxSec = 10, minSec = 5))

        val current = FolderTimeIndex.peek("/a")
        assertEquals(10L, current?.maxSec)
        assertEquals(5L, current?.minSec)
        assertEquals(1, FolderTimeIndex.snapshot().size)
    }

    @Test
    fun `replacing an identical entry does not bump revision`() {
        FolderTimeIndex.replace(entry("/a", 100))
        val revision = FolderTimeIndex.revision()

        FolderTimeIndex.replace(entry("/a", 100))

        assertEquals(revision, FolderTimeIndex.revision())
        assertEquals(100L, FolderTimeIndex.peek("/a")?.maxSec)
    }

    @Test
    fun `replaceAll replaces the whole index`() {
        FolderTimeIndex.replaceAll(listOf(entry("/a", 1), entry("/b", 2)), rebuiltAtSec = 5L)
        FolderTimeIndex.replaceAll(listOf(entry("/c", 3)), rebuiltAtSec = 6L)

        assertEquals(setOf("/c"), FolderTimeIndex.snapshot().keys)
        assertEquals(6L, FolderTimeIndex.rebuiltAt())
    }

    @Test
    fun `flush is a no-op when nothing changed`() {
        val dir = tmp.newFolder()
        FolderTimeIndex.load(dir)

        assertFalse(FolderTimeIndex.flush(dir))
        assertFalse(File(dir, FolderTimeIndex.FILE_NAME).exists())
    }

    @Test
    fun `flush writes again after a new change`() {
        val dir = tmp.newFolder()
        FolderTimeIndex.replace(entry("/a", 1))
        assertTrue(FolderTimeIndex.flush(dir))
        assertFalse(FolderTimeIndex.flush(dir))

        FolderTimeIndex.replace(entry("/b", 2))
        assertTrue(FolderTimeIndex.flush(dir))

        FolderTimeIndex.clear()
        assertEquals(setOf("/a", "/b"), FolderTimeIndex.load(dir).keys)
    }
}
