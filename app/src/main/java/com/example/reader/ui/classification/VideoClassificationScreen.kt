package com.example.reader.ui.classification

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.reader.data.classification.ClassificationImportPreview
import com.example.reader.data.classification.ClassificationLabel
import com.example.reader.data.classification.ClassificationRepository
import com.example.reader.data.classification.PersonGroup
import com.example.reader.data.model.MediaItem
import com.example.reader.data.repository.MediaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoClassificationScreen(
    repository: ClassificationRepository,
    media: MediaRepository,
    onBack: () -> Unit,
    onPlay: (Uri) -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val saved by repository.state.collectAsState()
    var inventory by remember { mutableStateOf(emptyList<MediaItem>()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<ClassificationImportPreview?>(null) }
    var reset by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<MediaItem?>(null) }
    var correctingPeople by remember { mutableStateOf(false) }
    var reviewingOpen by remember { mutableStateOf(false) }
    var editingAccepted by remember { mutableStateOf(false) }
    var selectedPeopleVideos by remember { mutableStateOf(emptySet<Uri>()) }
    var mergingWith by remember { mutableStateOf<PersonGroup?>(null) }
    var selectedOpenLabels by remember { mutableStateOf(emptySet<String>()) }
    var editingOpen by remember { mutableStateOf<String?>(null) }
    var openName by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<ClassificationLabel>()) }
    var group by remember { mutableStateOf<PersonGroup?>(null) }
    var query by remember { mutableStateOf("") }

    fun runOperation(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "操作失败：请检查媒体权限、文件格式或可用空间。" }
            finally { busy = false }
        }
    }

    LaunchedEffect(media, repository) {
        runOperation { repository.load(); inventory = media.classificationInventory() }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri?.scheme == ContentResolver.SCHEME_CONTENT) runOperation {
            val latest = media.classificationInventory()
            val count = withContext(Dispatchers.IO) {
                val output = resolver.openOutputStream(uri, "wt") ?: error("Unavailable output")
                output.use { repository.exportInventory(it, latest) }
            }
            inventory = latest
            message = "已导出 $count 条视频元数据，不包含视频或画面。"
        }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri?.scheme == ContentResolver.SCHEME_CONTENT) runOperation {
            preview = null
            val latest = media.classificationInventory()
            preview = withContext(Dispatchers.IO) {
                val input = resolver.openInputStream(uri) ?: error("Unavailable input")
                input.use { repository.previewImport(it, latest) }
            }
            inventory = latest
        }
    }

    val rows = remember(inventory, saved) {
        inventory.mapNotNull { item -> saved.classificationFor(item)?.let { item to it } }
    }
    val labels = remember(rows) { rows.flatMap { it.second.labels }.distinct().sortedBy { it.displayName } }
    val groups = remember(rows) {
        rows.flatMap { it.second.personGroups }.distinct().sortedWith(compareBy({ it.reportId }, { it.localId }))
    }
    val openLabels = remember(rows, saved) {
        rows.flatMap { saved.openLabelsFor(it.first) }.sorted().associateBy { it.lowercase(java.util.Locale.ROOT) }
    }
    val visible = remember(rows, saved, selected, selectedOpenLabels, group, query) {
        rows.filter { (item, result) -> result.labels.containsAll(selected) &&
            saved.openLabelsFor(item).map { it.lowercase(java.util.Locale.ROOT) }.containsAll(selectedOpenLabels) &&
            (group == null || group in result.personGroups) && item.name.contains(query.trim(), ignoreCase = true) }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("视频标签实验") }, navigationIcon = {
        TextButton(onClick = onBack) { Text("返回") }
    }) }) { padding ->
        Column(Modifier.padding(padding).padding(horizontal = 12.dp)) {
            Text("只处理系统媒体库中可验证的可见视频。导出包含文件名、路径及标识，请选择可信位置。")
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton(enabled = !busy, onClick = { export.launch("pixscroll-videos.json") }) { Text("导出清单") }
                TextButton(enabled = !busy, onClick = { import.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) { Text("预检结果") }
                TextButton(enabled = !busy, onClick = { runOperation { repository.load(); inventory = media.classificationInventory() } }) { Text("刷新") }
                TextButton(enabled = !busy, onClick = { reset = true }) { Text("清除数据") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { Text(it) }
            OutlinedTextField(query, { query = it }, label = { Text("文件名") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                (labels + selected).distinct().forEach { label ->
                    FilterChip(label in selected, { selected = if (label in selected) selected - label else selected + label },
                        { Text(label.displayName) })
                }
            }
            if (openLabels.isNotEmpty() || selectedOpenLabels.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items((openLabels.keys + selectedOpenLabels).toList()) { label ->
                        FilterChip(label in selectedOpenLabels, {
                            selectedOpenLabels = if (label in selectedOpenLabels) selectedOpenLabels - label else selectedOpenLabels + label
                        }, { Text(openLabels[label] ?: label) })
                    }
                }
            }
            if (groups.isNotEmpty() || group != null) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(groups + listOfNotNull(group).filterNot { it in groups }) { candidate ->
                        FilterChip(group == candidate, {
                            group = candidate.takeUnless { it == group }
                            selectedPeopleVideos = emptySet()
                            mergingWith = null
                        },
                            { Text("${candidate.displayName} · ${candidate.reportId.toString().take(8)}") })
                    }
                }
            }
            group?.let { current ->
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(onClick = { correctingPeople = !correctingPeople; selectedPeopleVideos = emptySet() }) { Text("人物组纠错") }
                    if (correctingPeople) {
                        // Changing a filter can hide previously checked rows. Never move hidden videos.
                        val canSplit = selectedPeopleVideos.isNotEmpty() && visible.any { (item, _) ->
                            item.uri in selectedPeopleVideos
                        }
                        TextButton(enabled = !busy && canSplit, onClick = {
                            val itemsToMove = visible.mapNotNull { (item, _) ->
                                item.takeIf { it.uri in selectedPeopleVideos }
                            }
                            runOperation {
                                val latest = media.classificationInventory()
                                inventory = latest
                                message = if (repository.splitPersonGroup(current, itemsToMove, latest)) {
                                    group = null; selectedPeopleVideos = emptySet(); "已拆分人物组。"
                                } else "请选择组内一部分视频。"
                            }
                        }) { Text("拆分所选") }
                        TextButton(enabled = !busy && groups.any { it != current }, onClick = { mergingWith = current }) { Text("合并到新组") }
                    }
                }
            }
            Text("${visible.size} 个视频 · 自动标签及匿名人物组仅供参考")
            LazyColumn(Modifier.weight(1f)) {
                items(visible) { (item, classification) ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text(item.name, style = MaterialTheme.typography.titleSmall)
                        Text((classification.labels.map { it.displayName } + saved.openLabelsFor(item)).joinToString(" · "))
                        if (correctingPeople && group != null && item.uri != null) {
                            val uri = item.uri
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Checkbox(uri in selectedPeopleVideos, { checked ->
                                    selectedPeopleVideos = if (checked) selectedPeopleVideos + uri else selectedPeopleVideos - uri
                                }, enabled = !busy)
                                TextButton(enabled = !busy, onClick = {
                                    val currentGroup = group ?: return@TextButton
                                    runOperation { if (repository.removePersonGroup(item, currentGroup)) message = "已移出人物组。" }
                                }) { Text("移出当前组") }
                            }
                        }
                        Row {
                            TextButton(enabled = item.uri != null, onClick = { item.uri?.let(onPlay) }) { Text("播放") }
                            TextButton(enabled = !busy, onClick = { editing = item; reviewingOpen = false; editingOpen = null }) { Text("纠正标签") }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }

    if (reset) {
        AlertDialog(onDismissRequest = { reset = false }, title = { Text("清除视频标签数据？") },
            text = { Text("清除本机保存的标签、人物组和纠正记录，不会删除视频或已导出的文件。") },
            confirmButton = { TextButton(onClick = {
                reset = false
                runOperation { repository.clearClassifications(resetCorrections = true); selected = emptySet(); group = null; message = "已清除标签数据。" }
            }) { Text("清除") } }, dismissButton = { TextButton(onClick = { reset = false }) { Text("取消") } })
    }
    preview?.let { report ->
        AlertDialog(onDismissRequest = { if (!busy) preview = null }, title = { Text("导入预检") },
            text = {
                Text(buildString {
                    append("匹配 ${report.matchedCount} / ${report.totalCount}，未找到 ${report.unmatchedCount}，冲突 ${report.conflictCount}，重复 ${report.duplicateCount}。")
                    if (report.skippedCount > 0) append("未解码出画面 ${report.skippedCount} 条，已跳过并保留原结果。")
                    append("仅保存匹配项；同一视频原自动结果会更新，手动排除仍保留。")
                })
            },
            confirmButton = { TextButton(enabled = !busy && report.matchedCount > 0, onClick = {
                preview = null
                runOperation {
                    val latest = media.classificationInventory()
                    val applied = repository.applyImport(report, latest)
                    inventory = latest
                    message = if (applied) "已保存 ${report.matchedCount} 条结果。" else "匹配结果已变化，请重新预检。"
                }
            }) { Text("确认保存") } },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("取消") } })
    }
    mergingWith?.let { source ->
        AlertDialog(onDismissRequest = { mergingWith = null }, title = { Text("选择要合并的另一组") },
            text = { LazyColumn(Modifier.heightIn(max = 340.dp)) {
                items(groups.filterNot { it == source }) { target ->
                    TextButton(enabled = !busy, onClick = {
                        mergingWith = null
                        runOperation {
                            val latest = media.classificationInventory()
                            inventory = latest
                            message = if (repository.mergePersonGroups(setOf(source, target), latest)) {
                                group = null; selectedPeopleVideos = emptySet(); "已合并为本机人物组。"
                            } else "无法合并当前所选组。"
                        }
                    }) { Text("${target.displayName} · ${target.reportId.toString().take(8)}") }
                }
            } }, confirmButton = { TextButton(onClick = { mergingWith = null }) { Text("取消") } })
    }
    editing?.let { item ->
        val excluded = saved.excludedLabelsFor(item)
        val available = saved.classificationFor(item)?.labels.orEmpty() + excluded
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("纠正标签") },
            text = { LazyColumn(Modifier.heightIn(max = 340.dp)) {
                item {
                    TextButton(onClick = { reviewingOpen = !reviewingOpen; editingOpen = null }) {
                        Text(if (reviewingOpen) "收起开放标签" else "查看开放标签候选与已接受标签")
                    }
                }
                if (reviewingOpen) {
                    items(saved.pendingOpenLabelsFor(item).sorted()) { label ->
                        Row {
                            TextButton(enabled = !busy, onClick = { editingOpen = label; openName = label; editingAccepted = false }) { Text("审核：$label") }
                            TextButton(enabled = !busy, onClick = { runOperation { repository.reviewOpenLabel(item, label, null) } }) { Text("拒绝") }
                        }
                    }
                    items(saved.openLabelsFor(item).sorted()) { label ->
                        TextButton(enabled = !busy, onClick = { editingOpen = label; openName = label; editingAccepted = true }) { Text("编辑：$label") }
                    }
                    if (editingOpen != null) item {
                        OutlinedTextField(openName, { if (it.length <= 32) openName = it }, label = { Text("标签名称，可改为已有名称") }, singleLine = true)
                        Row {
                            TextButton(enabled = !busy && openName.isNotBlank(), onClick = {
                                val source = editingOpen ?: return@TextButton
                                val target = openName
                                runOperation {
                                    val ok = if (editingAccepted) repository.editOpenLabel(item, source, target)
                                        else repository.reviewOpenLabel(item, source, target)
                                    if (ok) editingOpen = null else message = "标签未保存，请检查名称。"
                                }
                            }) { Text("保存标签") }
                            if (editingAccepted) TextButton(enabled = !busy, onClick = {
                                val source = editingOpen ?: return@TextButton
                                runOperation { if (repository.editOpenLabel(item, source, null)) editingOpen = null }
                            }) { Text("移除") }
                        }
                    }
                }
                items(available.sortedBy { it.displayName }) { label ->
                    TextButton(enabled = !busy, onClick = {
                        runOperation { repository.setLabelExcluded(item, label, label !in excluded) }
                    }) { Text("${if (label in excluded) "恢复" else "排除"} ${label.displayName}") }
                }
            } }, confirmButton = { TextButton(onClick = { editing = null }) { Text("完成") } })
    }
}
