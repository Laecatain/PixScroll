package com.example.reader.ui.classification

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.example.reader.data.classification.PersonGroup
import com.example.reader.data.classification.PersonGroupEdit
import com.example.reader.data.classification.PersonGroupPreview

internal fun PersonGroup.caption() = if (localId == PersonGroup.LOCAL_GROUP) displayName
    else "$displayName · ${reportId.toString().take(8)}"

@Composable
internal fun PersonGroupConfirmation(
    preview: PersonGroupPreview,
    directoryHints: Map<String, String>,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val edit = preview.edit
    val verb = when (edit) {
        is PersonGroupEdit.Remove -> "移出"
        is PersonGroupEdit.Split -> "拆分"
        is PersonGroupEdit.Merge -> "合并"
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("确认${verb}人物组？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when (edit) {
                    is PersonGroupEdit.Remove -> {
                        VideoReviewHeading(edit.video.stamp.name, directoryHints[edit.video.stamp.path])
                        Text("仅将这个视频移出「${edit.source.caption()}」，保留它的其他分组。")
                    }
                    is PersonGroupEdit.Split -> {
                        Text("「${edit.source.caption()}」将拆成两个本机组。")
                        Text("当前列表中勾选的 ${edit.selected.size} 个视频归入一组，剩余 ${preview.totalCount - edit.selected.size} 个归入另一组。")
                    }
                    is PersonGroupEdit.Merge -> {
                        Text("「${edit.source.caption()}」有 ${preview.sourceCount} 个视频。")
                        Text("「${edit.target.caption()}」有 ${preview.targetCount} 个视频。")
                        if (preview.overlapCount > 0) Text("两组重叠 ${preview.overlapCount} 个，只计算一次。")
                        Text("合并后共 ${preview.totalCount} 个视频，归入同一个本机组。")
                    }
                }
                if (preview.hiddenCount > 0) {
                    Text("其中 ${preview.hiddenCount} 个视频未显示在当前筛选结果中，也会修改分组。")
                }
                Text("这些视频的分组将以本机纠错为准，重新导入不会自动还原。视频文件不变。")
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("确认$verb") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}
