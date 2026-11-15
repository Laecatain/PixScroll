package com.example.reader.util

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * ADR-007：文件夹时间重建的口径（直接子文件 + 祖先传播）、覆盖语义与持久化。
 */
class FolderTimeRebuilderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() = FolderTimeIndex.clear()

    @After
    fun tearDown() = FolderTimeIndex.clear()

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

    private fun touch(dir: File, name: String, mtimeSec: Long) {
        val file = File(dir, name)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(4))
        file.setLastModified(mtimeSec * 1000L)
    }

    private fun rebuild(
        paths: List<File>,
        cacheDir: File = tmp.newFolder(),
        nowSec: Long = 9_000L,
        takenByPath: Map<String, Long> = emptyMap()
    ) = runBlocking {
        FolderTimeRebuilder.rebuild(
            folders = paths.map {
                FolderTimeRebuilder.FolderRef(it.absolutePath.hashCode().toLong(), it.absolutePath)
            },
            cacheDir = cacheDir,
            nowSec = nowSec,
            stat = ::statOf,
            dateTaken = { _ -> takenByPath }
        )
    }

    @Test
    fun `flat folder takes newest direct file`() {
        val root = tmp.newFolder()
        touch(root, "a.jpg", 1_000)
        touch(root, "b.jpg", 2_000)

        val changed = rebuild(listOf(root))

        assertEquals(1, changed)
        assertEquals(2_000L, FolderTimeIndex.peek(root.absolutePath)?.maxSec)
        assertEquals(1_000L, FolderTimeIndex.peek(root.absolutePath)?.minSec)
        assertEquals(2, FolderTimeIndex.peek(root.absolutePath)?.count)
    }

    @Test
    fun `date taken wins over file mtime`() {
        val root = tmp.newFolder()
        val photo = File(root, "photo.jpg")
        photo.writeBytes(ByteArray(4))
        photo.setLastModified(1_000L * 1000)

        rebuild(listOf(root), takenByPath = mapOf(photo.absolutePath to 5_000L))

        assertEquals(5_000L, FolderTimeIndex.peek(root.absolutePath)?.maxSec)
    }

    @Test
    fun `files without exif use file mtime`() {
        val root = tmp.newFolder()
        val photo = File(root, "photo.jpg")
        photo.writeBytes(ByteArray(4))
        photo.setLastModified(7_000L * 1000)
        val comic = File(root, "comic.jpg")
        comic.writeBytes(ByteArray(4))
        comic.setLastModified(3_000L * 1000)

        // 只有 photo 有拍摄时间；comic 用文件时间
        rebuild(listOf(root), takenByPath = mapOf(photo.absolutePath to 2_000L))

        // 有效时间分别是 2000 和 3000 → 取最大 3000
        assertEquals(3_000L, FolderTimeIndex.peek(root.absolutePath)?.maxSec)
    }

    @Test
    fun `parent folder only considers its own direct files`() {
        // 与旧版口径一致：父文件夹的时间不因子目录内容而改变
        val parent = tmp.newFolder()
        touch(parent, "old.jpg", 1_000)
        val child = File(parent, "Vol01")
        touch(child, "new.jpg", 5_000)

        rebuild(listOf(parent, child))

        assertEquals(5_000L, FolderTimeIndex.peek(child.absolutePath)?.maxSec)
        assertEquals(1_000L, FolderTimeIndex.peek(parent.absolutePath)?.maxSec)
    }

    @Test
    fun `folder without media gets no entry`() {
        val empty = tmp.newFolder()
        touch(empty, "note.txt", 3_000)

        val changed = rebuild(listOf(empty))

        assertEquals(0, changed)
        assertNull(FolderTimeIndex.peek(empty.absolutePath))
    }

    @Test
    fun `second rebuild without changes reports zero`() {
        val root = tmp.newFolder()
        touch(root, "a.jpg", 1_500)

        assertEquals(1, rebuild(listOf(root)))
        assertEquals(0, rebuild(listOf(root)))
    }

    @Test
    fun `rebuild can lower the stored time`() {
        val root = tmp.newFolder()
        touch(root, "a.jpg", 8_000)
        rebuild(listOf(root))
        assertEquals(8_000L, FolderTimeIndex.peek(root.absolutePath)?.maxSec)

        File(root, "a.jpg").setLastModified(2_000L * 1000)
        val changed = rebuild(listOf(root))

        assertEquals(1, changed)
        assertEquals(2_000L, FolderTimeIndex.peek(root.absolutePath)?.maxSec)
    }

    @Test
    fun `missing folder path is skipped`() {
        val root = tmp.newFolder()
        touch(root, "a.jpg", 1_000)
        val missing = File(root, "not-there")

        val changed = rebuild(listOf(root, missing))

        assertEquals(1, changed)
        assertNull(FolderTimeIndex.peek(missing.absolutePath))
    }

    @Test
    fun `result is persisted to disk`() {
        val root = tmp.newFolder()
        val cacheDir = tmp.newFolder()
        touch(root, "a.jpg", 4_200)

        rebuild(listOf(root), cacheDir = cacheDir)
        FolderTimeIndex.clear()

        val loaded = FolderTimeIndex.load(cacheDir)
        assertEquals(4_200L, loaded[root.absolutePath]?.maxSec)
        assertTrue(FolderTimeIndex.rebuiltAt() > 0L)
    }
}
