package com.example.reader.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 重建文件夹时间索引：为首页"按日期"排序计算「文件夹内媒体的最新文件时间」。
 *
 * 口径：
 * - 先取该目录**直接子文件**的最大 mtime（一次 `maxDepth = 1` 扫描）；
 * - 再把自己目录内的最大值**向上传播**给所有祖先文件夹（祖先必须出现在本次 folderPaths 中），
 *   这样 `Comics/Vol01` 的时间也能反映到 `Comics` 上。
 *
 * 成本：每个文件夹一次扫描，每个文件**恰好 1 次 stat**（[MediaTreeScanner]）。
 *
 * ADR-007 D3：只有重建（这里）能整体替换索引并允许时间变小；
 * 遍历被取消时直接抛出 CancellationException，不写任何值。
 */
object FolderTimeRebuilder {

    /** 与 MediaRepository.ALL_MEDIA_EXTENSIONS 保持一致。 */
    private val MEDIA_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "heic", "heif",
        "mp4", "mkv", "webm", "avi", "mov", "wmv", "flv", "3gp"
    )

    /** 与 MediaRepository.EXCLUDED_DIRS 保持一致。 */
    private val EXCLUDED_DIRS = setOf("Android", "cache", "tmp", "temp", "data")

    /**
     * @param stat 可注入，便于纯 JVM 单测；生产使用 [OsFileStat.stat]
     * @return 时间发生变化的文件夹数量（0 表示顺序无需变化）
     */
    suspend fun rebuild(
        folderPaths: Collection<String>,
        cacheDir: File?,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        stat: (String) -> MediaFileStat? = OsFileStat::stat
    ): Int = withContext(Dispatchers.IO) {
        val known = folderPaths.filter { it.isNotBlank() }.toSet()

        val directMax = LinkedHashMap<String, Long>()
        val directMin = HashMap<String, Long>()
        val directCount = HashMap<String, Int>()

        for (path in known) {
            currentCoroutineContext().ensureActive()
            val files = MediaTreeScanner.scan(
                rootPath = path,
                mediaExtensions = MEDIA_EXTENSIONS,
                excludedDirs = EXCLUDED_DIRS,
                stat = stat,
                maxDepth = 1
            )
            if (files.isEmpty()) continue
            directMax[path] = files.maxOf { it.modifiedSec }
            directMin[path] = files.minOf { it.modifiedSec }
            directCount[path] = files.size
        }

        if (directMax.isEmpty()) {
            // 没有任何可用的文件时间：清空并记录"已重建"，避免每次进首页都重复扫描
            FolderTimeIndex.replaceAll(emptyList(), nowSec)
            FolderTimeIndex.flush(cacheDir)
            return@withContext 0
        }

        // 祖先传播：/a/b/c 的最大值同时抬升 /a/b 与 /a（仅限本次已知的文件夹）
        val aggregated = HashMap<String, Long>(directMax.size * 2)
        aggregated.putAll(directMax)
        for ((path, max) in directMax) {
            // 用 File.parentFile 而不是字符串截断：兼容 Windows（单测）与 Android 的路径分隔符
            var parent = File(path).parentFile?.path
            while (parent != null) {
                if (parent in known) {
                    val current = aggregated[parent]
                    if (current == null || max > current) aggregated[parent] = max
                }
                parent = File(parent).parentFile?.path
            }
        }

        var changed = 0
        val entries = ArrayList<FolderTimeEntry>(aggregated.size)
        for ((path, max) in aggregated) {
            if (FolderTimeIndex.peek(path)?.maxSec != max) changed++
            entries.add(
                FolderTimeEntry(
                    path = path,
                    maxSec = max,
                    minSec = directMin[path] ?: max,
                    count = directCount[path] ?: 0,
                    folderId = 0L,
                    computedAtSec = nowSec
                )
            )
        }

        FolderTimeIndex.replaceAll(entries, nowSec)
        FolderTimeIndex.flush(cacheDir)
        changed
    }
}
