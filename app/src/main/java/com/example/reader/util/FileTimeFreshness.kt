package com.example.reader.util

/**
 * 媒体库记录的时间与文件实际 mtime 是否已经不一致。
 *
 * 用途：文件管理器（如 MT 管理器）改了文件时间后，Android 媒体库不会立即更新；
 * 这里用一个很宽的容差判断"是否需要让 MediaScanner 重扫这个文件"。
 *
 * - 任一侧 <= 0（未知/无 EXIF 记录）时不做判断；
 * - 容差默认 2 秒，避免秒级取整造成的反复重扫。
 */
fun isFileTimeStale(dbModifiedSec: Long, fileMtimeSec: Long, toleranceSec: Long = 2L): Boolean {
    if (dbModifiedSec <= 0L || fileMtimeSec <= 0L) return false
    val diff = dbModifiedSec - fileMtimeSec
    return if (diff >= 0) diff > toleranceSec else -diff > toleranceSec
}

/**
 * 从一次目录扫描结果里挑出"媒体库时间已过期"的文件路径。
 * 纯函数，便于单测；IO 只在外层。
 */
fun findStaleTimePaths(
    dbModifiedByPath: Map<String, Long>,
    files: List<MediaFileInfo>,
    toleranceSec: Long = 2L
): List<String> = files.asSequence()
    .filter { info ->
        dbModifiedByPath[info.path]?.let { isFileTimeStale(it, info.modifiedSec, toleranceSec) } == true
    }
    .map { it.path }
    .toList()
