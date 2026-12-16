package com.example.reader.ui.classification

import com.example.reader.data.classification.ClassificationLabel
import com.example.reader.data.classification.ClassificationState
import com.example.reader.data.classification.PersonGroup
import com.example.reader.data.classification.VideoClassification
import com.example.reader.data.model.MediaItem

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
