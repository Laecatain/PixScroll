package com.example.reader.util

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ThumbnailFilesTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun `overlapping requests share one producer and a synchronous callback never waits`() = runBlocking {
        val target = File(directory.root, "frame.jpg")
        lateinit var waiter: Deferred<File?>
        val result = ThumbnailFiles.generate(target) {
            waiter = async(start = CoroutineStart.UNDISPATCHED) {
                ThumbnailFiles.generate(target) { error("duplicate extraction") }
            }
            assertFalse(waiter.isCompleted)
            assertNull(ThumbnailFiles.save(target) { error("duplicate save") })
            assertTrue(ThumbnailFiles.publish(target) { it.write(1); true })
            target
        }
        assertEquals(target, result)
        assertEquals(target, waiter.await())
        assertEquals(target, ThumbnailFiles.generate(target) { error("cache miss") })
    }

    @Test
    fun `failed producer releases slot and empty disk file can be rebuilt`() = runBlocking {
        val target = directory.newFile("empty.jpg")
        assertNull(ThumbnailFiles.save(target) { null })
        assertEquals(target, ThumbnailFiles.generate(target) {
            assertTrue(ThumbnailFiles.publish(target) { it.write(1); true })
            target
        })
        assertEquals(1L, target.length())
    }

    @Test
    fun `failed encoding leaves old file intact and removes temporary files`() {
        val target = directory.newFile("cached.jpg").apply { writeText("original") }
        assertFalse(ThumbnailFiles.publish(target) { it.write(1); false })
        assertFalse(ThumbnailFiles.publish(target) { true })
        try {
            ThumbnailFiles.publish(target) { it.write(2); throw IOException("aborted") }
            error("expected failure")
        } catch (_: IOException) {
            assertEquals("original", target.readText())
            assertEquals(listOf(target), directory.root.listFiles()?.toList())
        }
    }
}
