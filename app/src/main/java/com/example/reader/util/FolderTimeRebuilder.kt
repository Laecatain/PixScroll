package com.example.reader.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 重建文件夹时间索引：为首页"按日期"排序计算「文件夹内媒体的最新有效时间」。
 *
 * 有效时间的口径与旧版文件夹排序**完全一致**：
 * `有效时间 = DATE_TAKEN > 0 ? DATE_TAKEN : 文件 mtime`
 * —— 相机照片仍按拍摄时间，没有 EXIF 的图片（漫画/下载）才用文件时间，
 * 这样用户用文件管理器改的时间也能生效。
 *
 * 聚合口径：只统计该目录**直接子文件**（与媒体库 PARENT 一致），
 * 再把自己目录内的最大值**向上传播**给已知的祖先文件夹。
 *
 * 成本：每个文件夹 1 次 listdir + 每个文件 1 次 stat（[MediaTreeScanner]）。
 */
object FolderTimeRebuilder {

    /** 一个待重建的文件夹：id 用于查拍摄时间，path 用于扫描与索引键。 */
    data class FolderRef(val id: Long, val path: String)

    /** 与 MediaRepository.ALL_MEDIA_EXTENSIONS 保持一致。 */
    private val MEDIA_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "heic", "heif",
        "mp4", "mkv", "webm", "avi", "mov", "wmv", "flv", "3gp"
    )

    /** 与 MediaRepository.EXCLUDED_DIRS 保持一致。 */
    private val EXCLUDED_DIRS = setOf("Android", "cache", "tmp", "temp", "data")

    /**
     * @param stat 可注入（测试用）；生产为 [OsFileStat.stat]
     * @param dateTaken 按文件夹查询「路径 → 拍摄时间」，0/缺失表示无 EXIF
     * @return 时间发生变化的文件夹数量
     */
    suspend fun rebuild(
        folders: Collection<FolderRef>,
        cacheDir: File?,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        stat: (String) -> MediaFileStat? = OsFileStat::stat,
        dateTaken: (folderId: Long) -> Map<String, Long> = { emptyMap() }
    ): Int = withContext(Dispatchers.IO) {
        val refs = folders.filter { it.path.isNotBlank() }
        val known = refs.map { it.path }.toSet()

        val directMax = LinkedHashMap<String, Long>()
        val directMin = HashMap<String, Long>()
        val directCount = HashMap<String, Int>()

        for (ref in refs) {
            currentCoroutineContext().ensureActive()
            val files = MediaTreeScanner.scan(
                rootPath = ref.path,
                mediaExtensions = MEDIA_EXTENSIONS,
                excludedDirs = EXCLUDED_DIRS,
                stat = stat,
                maxDepth = 1
            )
            if (files.isEmpty()) continue

            val takenByPath = dateTaken(ref.id)
            var max = Long.MIN_VALUE
            var min = Long.MAX_VALUE
            var count = 0
            for (info in files) {
                val effective = takenByPath[info.path]?.takeIf { it > 0 } ?: info.modifiedSec
                if (effective > max) max = effective
                if (effective < min) min = effective
                count++
            }
            if (count == 0) continue

            directMax[ref.path] = max
            directMin[ref.path] = min
            directCount[ref.path] = count
        }

        if (directMax.isEmpty()) {
            FolderTimeIndex.replaceAll(emptyList(), nowSec)
            FolderTimeIndex.flush(cacheDir)
            return@withContext 0
        }

        // 祖先传播：/a/b/c 的最大值同时抬升 /a/b 与 /a（仅限本次已知的文件夹）
        val aggregated = HashMap<String, Long>(directMax.size * 2)
        aggregated.putAll(directMax)
        for ((path, max) in directMax) {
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
