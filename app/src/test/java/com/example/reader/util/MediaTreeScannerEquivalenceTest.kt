package com.example.reader.util

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 等价性回归：新扫描器必须与旧的 `walkTopDown().maxDepth(4)` 选出的文件集合完全一致。
 * （用于防止 maxDepth / 隐藏目录 / .nomedia 的边界漂移）
 */
class MediaTreeScannerEquivalenceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val mediaExtensions = setOf("jpg", "jpeg", "png", "mp4")
    private val excludedDirs = setOf("Android", "cache", "tmp", "temp", "data")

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

    /** 旧实现（改造前 MediaRepository.walkMediaFiles 的逐行复刻）。 */
    private fun legacyWalk(root: File): Set<String> =
        root.walkTopDown()
            .maxDepth(4)
            .onEnter { file ->
                if (file.isDirectory) {
                    if (file.name.startsWith(".") || file.name in excludedDirs) return@onEnter false
                    if (File(file, ".nomedia").exists()) return@onEnter false
                }
                true
            }
            .filter { file -> file.isFile && file.extension.lowercase() in mediaExtensions }
            .map { it.absolutePath }
            .toSet()

    private fun newWalk(root: File): Set<String> =
        MediaTreeScanner.scan(root.absolutePath, mediaExtensions, excludedDirs, ::statOf)
            .map { it.path }
            .toSet()

    private fun file(dir: File, name: String): File {
        val f = File(dir, name)
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(4))
        return f
    }

    @Test
    fun `matches legacy walk on a deep tree`() {
        val root = tmp.newFolder()
        var current = root
        file(current, "d1.jpg")
        for (level in 2..7) {
            current = File(current, "level$level")
            current.mkdirs()
            file(current, "photo$level.jpg")
        }
        // 子目录里放一个非媒体文件
        file(current, "note.txt")

        assertEquals(legacyWalk(root), newWalk(root))
    }

    @Test
    fun `matches legacy walk with nomedia hidden and excluded dirs`() {
        val root = tmp.newFolder()
        file(root, "a.jpg")

        val nomedia = File(root, "private").apply { mkdirs() }
        file(nomedia, ".nomedia")
        file(nomedia, "secret.jpg")

        val hidden = File(root, ".hidden").apply { mkdirs() }
        file(hidden, "x.jpg")

        file(File(root, "Android").apply { mkdirs() }, "y.jpg")
        file(File(root, "cache").apply { mkdirs() }, "z.jpg")

        val deep = File(root, "ok/deep").apply { mkdirs() }
        file(deep, "kept.jpg")

        assertEquals(legacyWalk(root), newWalk(root))
    }

    @Test
    fun `matches legacy walk when the root itself is hidden or excluded`() {
        val hiddenRoot = File(tmp.root, ".hiddenroot").apply { mkdirs() }
        file(hiddenRoot, "a.jpg")

        val excludedRoot = File(tmp.root, "Android").apply { mkdirs() }
        file(excludedRoot, "b.jpg")

        assertEquals(legacyWalk(hiddenRoot), newWalk(hiddenRoot))
        assertEquals(legacyWalk(excludedRoot), newWalk(excludedRoot))
    }

    @Test
    fun `matches legacy walk for hidden media files`() {
        val root = tmp.newFolder()
        file(root, ".weird.jpg")
        file(root, "normal.png")

        assertEquals(legacyWalk(root), newWalk(root))
    }
}
