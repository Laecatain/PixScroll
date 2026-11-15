package com.example.reader.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * ADR-007 D6：单次 stat 扫描器的过滤语义与 stat 次数。
 *
 * 用真实临时目录 + 可注入的 stat 实现（JVM），不依赖 android.system.Os。
 */
class MediaTreeScannerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val mediaExtensions = setOf("jpg", "png", "mp4")
    private val excludedDirs = setOf("Android", "cache")

    private var statCalls = 0

    private val countingStat: (String) -> MediaFileStat? = { path ->
        statCalls++
        statOf(path)
    }

    private fun statOf(path: String): MediaFileStat? {
        val file = File(path)
        if (!file.exists()) return null
        return MediaFileStat(
            path = path,
            size = if (file.isDirectory) 0L else file.length(),
            modifiedSec = file.lastModified() / 1000,
            isDirectory = file.isDirectory,
            isRegularFile = file.isFile
        )
    }

    private fun file(dir: File, name: String, bytes: Int = 4): File {
        val f = File(dir, name)
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(bytes))
        return f
    }

    private fun scan(root: File, maxDepth: Int = MediaTreeScanner.DEFAULT_MAX_DEPTH): List<MediaFileInfo> =
        MediaTreeScanner.scan(root.absolutePath, mediaExtensions, excludedDirs, countingStat, maxDepth)

    @Test
    fun `collects media files directly in root`() {
        val root = tmp.newFolder()
        file(root, "a.jpg")
        file(root, "b.mp4")
        file(root, "c.txt")

        val result = scan(root)

        assertEquals(setOf("a.jpg", "b.mp4"), result.map { it.name }.toSet())
    }

    @Test
    fun `recurses into subdirectories`() {
        val root = tmp.newFolder()
        file(root, "a.jpg")
        file(File(root, "sub"), "b.png")

        val result = scan(root)

        assertEquals(setOf("a.jpg", "b.png"), result.map { it.name }.toSet())
    }

    @Test
    fun `maxDepth one only returns direct children`() {
        val root = tmp.newFolder()
        file(root, "a.jpg")
        file(File(root, "sub"), "b.png")

        val result = scan(root, maxDepth = 1)

        assertEquals(setOf("a.jpg"), result.map { it.name }.toSet())
    }

    @Test
    fun `stops at default max depth`() {
        val root = tmp.newFolder()
        file(File(root, "d1"), "f1.jpg")
        file(File(File(root, "d1"), "d2"), "f2.jpg")
        file(File(File(File(root, "d1"), "d2"), "d3"), "f3.jpg")
        file(File(File(File(File(root, "d1"), "d2"), "d3"), "d4"), "f4.jpg")

        val result = scan(root)

        // 文件位于深度 2..4 时收录，深度 5 的 f4 被排除
        assertEquals(setOf("f1.jpg", "f2.jpg", "f3.jpg"), result.map { it.name }.toSet())
    }

    @Test
    fun `skips directories containing nomedia`() {
        val root = tmp.newFolder()
        val hidden = File(root, "private")
        file(hidden, ".nomedia")
        file(hidden, "secret.jpg")
        file(root, "visible.jpg")

        val result = scan(root)

        assertEquals(setOf("visible.jpg"), result.map { it.name }.toSet())
    }

    @Test
    fun `skips hidden and excluded directories`() {
        val root = tmp.newFolder()
        file(File(root, ".hidden"), "a.jpg")
        file(File(root, "Android"), "b.jpg")
        file(File(root, "cache"), "c.jpg")
        file(File(root, "ok"), "d.jpg")

        val result = scan(root)

        assertEquals(setOf("d.jpg"), result.map { it.name }.toSet())
    }

    @Test
    fun `keeps hidden media files`() {
        val root = tmp.newFolder()
        file(root, ".weird.jpg")

        val result = scan(root)

        assertEquals(listOf(".weird.jpg"), result.map { it.name })
    }

    @Test
    fun `matches extension case insensitively`() {
        val root = tmp.newFolder()
        file(root, "PHOTO.JPG")

        val result = scan(root)

        assertEquals(1, result.size)
        assertEquals("jpg", result[0].extension)
    }

    @Test
    fun `pays exactly one stat per entry`() {
        val root = tmp.newFolder()
        file(root, "a.jpg")
        file(root, "b.jpg")
        file(File(root, "sub"), "c.jpg")

        statCalls = 0
        val result = scan(root)

        assertEquals(3, result.size)
        // root + a.jpg + b.jpg + sub + sub/c.jpg = 5 个条目 → 5 次 stat
        assertEquals(5, statCalls)
    }

    @Test
    fun `skips entries whose stat fails`() {
        val root = tmp.newFolder()
        file(root, "a.jpg")
        val b = file(root, "b.jpg")

        val flaky: (String) -> MediaFileStat? = { path ->
            if (path == b.absolutePath) null else statOf(path)
        }
        val result = MediaTreeScanner.scan(root.absolutePath, mediaExtensions, excludedDirs, flaky)

        assertEquals(setOf("a.jpg"), result.map { it.name }.toSet())
    }

    @Test
    fun `returns empty when root is not a directory`() {
        val root = tmp.newFolder()
        val notADir = file(root, "single.jpg")

        assertTrue(scan(notADir).isEmpty())
    }
}
