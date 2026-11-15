package com.example.reader.util

import com.example.reader.data.model.MediaFolder
import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder

/**
 * 文件夹"按日期"排序时使用的键。
 *
 * 优先文件时间索引（`folder_time_index.json`，反映用户改过的文件时间）；
 * 索引里没有该文件夹时，回退到媒体库时间（[MediaFolder.sortTimeSec]）。
 */
fun MediaFolder.effectiveSortTime(): Long =
    FolderTimeIndex.peek(folderPath)?.maxSec ?: sortTimeSec

/**
 * 首页文件夹的统一排序器。
 *
 * 仓库首次加载和"回到首页后重新应用文件时间"共用同一份逻辑，
 * 避免两处顺序不一致。
 */
fun folderComparator(mode: SortMode, order: SortOrder): Comparator<MediaFolder> {
    val base: Comparator<MediaFolder> = when (mode) {
        SortMode.NAME -> compareBy { it.folderName.lowercase() }
        SortMode.DATE -> compareByDescending<MediaFolder> { it.effectiveSortTime() }
            .thenBy { it.folderName }
        SortMode.SIZE -> compareByDescending { it.mediaCount }
    }
    return if (order == SortOrder.ASC) base.reversed() else base
}
