package com.example.reader.util

import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * 一次 `stat` 得到的条目属性（ADR-007 D6）。
 *
 * 关键点：类型、大小、mtime 来自**同一次**系统调用，而不是
 * `isDirectory()` + `isFile()` + `length()` + `lastModified()` 各来一次。
 */
data class MediaFileStat(
    val path: String,
    val size: Long,
    val modifiedSec: Long,
    val isDirectory: Boolean,
    val isRegularFile: Boolean
)

/** 扫描结果中的媒体文件条目。 */
data class MediaFileInfo(
    val path: String,
    val name: String,
    val extension: String,
    val size: Long,
    val modifiedSec: Long
)

/**
 * 基于单次 `Os.stat` 的目录扫描器（ADR-007 D6）。
 *
 * 与原来的 `File.walkTopDown()` / `File.listFiles()` 相比：
 * - 每个条目只付 **1 次** stat（原来 2–4 次）；
 * - 顺手带回 size 与 mtime，供文件夹时间索引使用；
 * - `.nomedia` 通过目录**文件名列表**判定，不需要额外 stat。
 *
 * 语义与 `walkMediaFiles` 保持一致：跳过隐藏目录、`excludedDirs`、含 `.nomedia` 的目录，
 * 只收集扩展名在 `mediaExtensions` 内的普通文件，最大深度 [DEFAULT_MAX_DEPTH]。
 *
 * [stat] 可注入，便于纯 JVM 单测（生产用 [OsFileStat.stat]）。
 */
object MediaTreeScanner {

    /** 与 `walkTopDown().maxDepth(4)` 对齐：root 为深度 0，文件最深位于深度 4。 */
    const val DEFAULT_MAX_DEPTH = 4

    fun scan(
        rootPath: String,
        mediaExtensions: Set<String>,
        excludedDirs: Set<String>,
        stat: (String) -> MediaFileStat?,
        maxDepth: Int = DEFAULT_MAX_DEPTH
    ): List<MediaFileInfo> {
        val out = ArrayList<MediaFileInfo>()
        val rootStat = stat(rootPath) ?: return out
        if (!rootStat.isDirectory) return out
        // 与旧 walkTopDown 的 onEnter 对齐：根目录本身是隐藏目录/排除目录时，整棵跳过
        val rootName = File(rootPath).name
        if (rootName.startsWith(".") || rootName in excludedDirs) return out

        val dirStack = ArrayDeque<String>()
        val depthStack = ArrayDeque<Int>()
        dirStack.addLast(rootPath)
        depthStack.addLast(0)

        while (dirStack.isNotEmpty()) {
            val dir = dirStack.removeLast()
            val depth = depthStack.removeLast()
            // 该目录下的文件深度为 depth + 1，超过上限就整层跳过
            if (depth + 1 > maxDepth) continue

            val names = try {
                File(dir).list()
            } catch (_: SecurityException) {
                null
            } ?: continue

            // .nomedia 只需看名字，不需要额外 stat
            if (names.contains(NOMEDIA)) continue

            for (name in names) {
                val path = File(dir, name).path
                val fileStat = stat(path) ?: continue

                if (fileStat.isDirectory) {
                    // 子目录的文件深度为 depth + 2
                    if (depth + 2 > maxDepth) continue
                    if (name.startsWith(".") || name in excludedDirs) continue
                    dirStack.addLast(path)
                    depthStack.addLast(depth + 1)
                    continue
                }

                if (!fileStat.isRegularFile) continue

                val extension = name.substringAfterLast('.', "").lowercase()
                if (extension !in mediaExtensions) continue

                out.add(
                    MediaFileInfo(
                        path = path,
                        name = name,
                        extension = extension,
                        size = fileStat.size,
                        modifiedSec = fileStat.modifiedSec
                    )
                )
            }
        }
        return out
    }

    private const val NOMEDIA = ".nomedia"
}

/**
 * 生产环境的 [MediaTreeScanner] stat 实现：一次 `Os.stat` 拿到类型 + 大小 + mtime。
 * 失败（权限、竞态删除、非法路径）返回 null，由扫描器跳过该条目。
 */
object OsFileStat {

    fun stat(path: String): MediaFileStat? = try {
        // 公开 API 只有单参数 Os.stat(String)，直接返回 StructStat
        val struct = Os.stat(path)
        val type = struct.st_mode and OsConstants.S_IFMT
        MediaFileStat(
            path = path,
            size = struct.st_size,
            // st_mtime is the same whole-second timestamp and is available on API 26.
            modifiedSec = struct.st_mtime,
            isDirectory = type == OsConstants.S_IFDIR,
            isRegularFile = type == OsConstants.S_IFREG
        )
    } catch (_: Exception) {
        null
    }
}
