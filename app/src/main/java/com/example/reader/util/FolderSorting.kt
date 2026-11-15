package com.example.reader.util

import com.example.reader.data.model.MediaFolder
import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder

/**
 * 文件夹"按日期"排序时使用的键。
 *
 * **与旧版完全一致**：只用媒体库时间（[MediaFolder.sortTimeSec] = max(拍摄时间, 修改时间)）。
 * 文件时间被文件管理器改过时，由 MediaScanner 重扫让媒体库自己更新，
 * 排序逻辑本身不绕过媒体库。
 */
fun MediaFolder.effectiveSortTime(): Long = sortTimeSec

/**
 * 首页文件夹的统一排序器（与改造前的比较器等价）。
 */
fun folderComparator(mode: SortMode, order: SortOrder): Comparator<MediaFolder> {
    val base: Comparator<MediaFolder> = when (mode) {
        SortMode.NAME -> compareBy { it.folderName.lowercase() }
        SortMode.DATE -> compareByDescending<MediaFolder> { it.effectiveSortTime() }
        SortMode.SIZE -> compareByDescending { it.mediaCount }
    }
    return if (order == SortOrder.ASC) base.reversed() else base
}
