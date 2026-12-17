package com.example.reader.ui.classification

import com.example.reader.data.classification.ClassificationLabel
import com.example.reader.data.classification.ClassificationState
import com.example.reader.data.classification.PersonGroup
import com.example.reader.data.classification.VideoClassification
import com.example.reader.data.model.MediaItem

internal fun classificationEmptyMessage(
    unavailable: Boolean,
    videoPermission: Boolean,
    hasVideos: Boolean,
    hasSaved: Boolean,
    hasMatches: Boolean,
): String = when {
    !hasVideos && !videoPermission -> "未获得完整视频访问权限。请在系统设置中检查视频权限后刷新。"
    unavailable -> "无法读取视频或分类记录，请检查权限后刷新。"
    !hasVideos -> "没有可核验的可见视频。请检查视频权限和媒体库。"
    !hasSaved -> "尚未导入分类结果。导出清单，在电脑分类后用「预检结果」导入。"
    !hasMatches -> "已有分类记录，但没有匹配到当前可见的视频。请核对视频位置并刷新。"
    else -> "没有视频同时符合所有条件。试试清除筛选。"
}

/** Only pass rows already matched by classificationFor(item) against this snapshot. */
internal fun filterClassificationRows(
    rows: List<Pair<MediaItem, VideoClassification>>,
    saved: ClassificationState,
    selected: Set<ClassificationLabel>,
    selectedOpenLabels: Set<String>,
    group: PersonGroup?,
    query: String,
): List<Pair<MediaItem, VideoClassification>> {
    val name = query.trim()
    if (name.isEmpty() && group == null && selected.isEmpty() && selectedOpenLabels.isEmpty()) return rows
    return rows.filter { (item, result) ->
        (group == null || group in result.personGroups) &&
            (selected.isEmpty() || result.labels.containsAll(selected)) &&
            (name.isEmpty() || item.name.contains(name, ignoreCase = true)) &&
            saved.hasOpenLabels(result.identity, selectedOpenLabels)
    }
}
