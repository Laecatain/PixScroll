package com.example.reader.util

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AtomicCacheWriteTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `failed write keeps previous snapshot and cleans the staging file`() {
        val target = temp.newFile("cache.json")
        target.writeText("old")
        assertThrows(IOException::class.java) {
            target.writeCacheAtomically { writer ->
                writer.write("partial")
                writer.flush()
                assertEquals("old", target.readText())
                throw IOException("interrupted")
            }
        }
        assertEquals("old", target.readText())
        assertEquals(listOf(target), temp.root.listFiles()!!.toList())
    }

    @Test
    fun `overlapping writes publish whole snapshots with independent staging files`() {
        val target = temp.root.resolve("cache.json")
        target.writeCacheAtomically { outer ->
            outer.write("开始")
            outer.flush()
            assertFalse(target.exists())
            target.writeCacheAtomically { it.write("inner") }
            outer.write("结束")
            outer.flush()
            assertEquals("inner", target.readText())
        }
        assertEquals("开始结束", target.readText())
        assertEquals(listOf(target), temp.root.listFiles()!!.toList())
    }

    @Test
    fun `empty folders replace old cache with existing strategy header and empty array`() {
        val target = temp.newFile("folders_cache.json")
        target.writeText("[{\"id\":1,\"name\":\"old\"}]")
        FolderCache.saveFolders(temp.root, emptyList(), "EARLIEST", "EXACT_1S")
        assertEquals("EARLIEST|EXACT_1S\n[]", target.readText())
    }

    @Test
    fun `mixed search snapshot round trips synthetic negative IDs and full paths`() {
        val builder = SearchIndex.Builder()
        builder.add(7L, "known.jpg", 2L, "image/jpeg", 12L, 34L, "/DCIM/known.jpg", 0, 10, 20)
        val path = "/DCIM/补扫.mp4"
        val id = path.hashCode().toLong() or Long.MIN_VALUE
        builder.add(id, "补扫.mp4", 2L, "video/mp4", 56L, 78L, path, 0, 0, 0)
        val entries = builder.build()
        SearchIndex().apply { build(entries) }.saveToDisk(temp.root)

        val restored = SearchIndex()
        assertTrue(restored.loadFromDisk(temp.root))
        assertEquals(entries, restored.snapshot())
        assertEquals(id, restored.search("补扫").single().id)
    }

    @Test
    fun `empty search snapshot removes stale disk index`() {
        val target = temp.newFile("search_index.json")
        target.writeText("[[1,\"old.jpg\",2,1,3,4,\"/old.jpg\",0,5,6]]")
        SearchIndex().saveToDisk(temp.root)
        assertFalse(target.exists())
        assertFalse(SearchIndex().loadFromDisk(temp.root))
    }
}
