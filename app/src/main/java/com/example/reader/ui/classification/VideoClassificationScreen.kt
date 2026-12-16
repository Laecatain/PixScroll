package com.example.reader.ui.classification

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.example.reader.data.classification.InventoryRow
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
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
import com.example.reader.data.classification.ClassificationCapacityException
import com.example.reader.data.classification.ClassificationImportPreview
import com.example.reader.data.classification.ImportContentException
import com.example.reader.data.classification.contentChecks
import com.example.reader.data.classification.ClassificationLabel
import com.example.reader.data.classification.ClassificationRepository
import com.example.reader.data.classification.ClassificationRestorePreview
import com.example.reader.data.classification.PersonGroup
import com.example.reader.data.model.MediaItem
import com.example.reader.data.repository.MediaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoClassificationScreen(
    repository: ClassificationRepository,
    media: MediaRepository,
    onBack: () -> Unit,
    onPlay: (Uri) -> Unit,
) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    val saved by repository.state.collectAsState()
    var inventory by remember { mutableStateOf(emptyList<MediaItem>()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var capacityError by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<ClassificationImportPreview?>(null) }
    var reset by remember { mutableStateOf(false) }
    var fingerprintDialog by remember { mutableStateOf<List<List<InventoryRow>>?>(null) }
    var hashing by remember { mutableStateOf<Job?>(null) }
    // Never put a sensitive manifest in saved state. A recreated screen must start over.
    var pendingExport by remember { mutableStateOf<ByteArray?>(null) }
    var fingerprintBatch by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("1") }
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
    // Backup passwords and files are ephemeral page state, never saved state. Restoring can
    // invalidate filters, dialogs and pending exports built from the previous classifications.
    var backupDestination by remember { mutableStateOf<Uri?>(null) }
    var restoreSource by remember { mutableStateOf<Uri?>(null) }
    var restorePreview by remember { mutableStateOf<ClassificationRestorePreview?>(null) }
    var backupWorking by remember { mutableStateOf<String?>(null) }

    fun runOperation(
        failureMessage: String = "操作失败：请检查媒体权限、文件格式或可用空间。",
        backupLabel: String? = null,
        block: suspend () -> Unit,
    ) {
        if (busy) return
        busy = true
        backupWorking = backupLabel
        message = null
        // Enter the password cleanup block even if the page is disposed before the next dispatch.
        val start = if (backupLabel != null) kotlinx.coroutines.CoroutineStart.UNDISPATCHED
            else kotlinx.coroutines.CoroutineStart.DEFAULT
        scope.launch(start = start) {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (e: ClassificationCapacityException) { capacityError = e.limit.description }
            catch (_: ImportContentException) { message = "视频内容校验失败，未保存。请重新核对视频副本与清单。" }
            catch (_: Exception) { message = failureMessage }
            finally { busy = false; backupWorking = null }
        }
    }

    fun clearRestoredUi() {
        preview = null
        pendingExport = null
        fingerprintDialog = null
        hashing = null
        fingerprintBatch = "1"
        selected = emptySet()
        group = null
        correctingPeople = false
        selectedPeopleVideos = emptySet()
        mergingWith = null
        selectedOpenLabels = emptySet()
        editing = null
        reviewingOpen = false
        editingAccepted = false
        editingOpen = null
        openName = ""
        query = ""
        reset = false
        capacityError = null
        restorePreview = null
        restoreSource = null
        backupDestination = null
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
    val saveFingerprint = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val data = pendingExport
        pendingExport = null
        if (uri?.scheme == ContentResolver.SCHEME_CONTENT) {
            if (data == null) message = "指纹清单已失效，请重新计算。"
            else runOperation {
                withContext(Dispatchers.IO) {
                    resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        val column = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (cursor.moveToFirst() && column >= 0 && !cursor.isNull(column)) {
                            check(cursor.getLong(column) <= 0) { "Destination is not empty" }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    val output = resolver.openOutputStream(uri, "w") ?: error("Unavailable output")
                    output.use { it.write(data) }
                }
                message = "已导出本批指纹清单，请妥善保管。"
            }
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
    // The password dialog opens only after these pickers return. The destination is checked and
    // written later through one "rw" descriptor, never through a truncating "w"/"wt" stream.
    val saveBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri?.scheme == ContentResolver.SCHEME_CONTENT) {
            restorePreview = null
            backupDestination = uri
        }
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri?.scheme == ContentResolver.SCHEME_CONTENT) {
            restorePreview = null
            restoreSource = uri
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
            Text("清单只含可验证的可见视频；加密备份还包含失联视频的纠错。导出含文件名、路径及标识，请选择可信位置。")
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton(enabled = !busy, onClick = { saveBackup.launch(newClassificationBackupName()) }) { Text("导出备份") }
                TextButton(enabled = !busy, onClick = { openBackup.launch(arrayOf("*/*")) }) { Text("恢复备份") }
                TextButton(enabled = !busy, onClick = { export.launch("pixscroll-videos.json") }) { Text("导出清单") }
                TextButton(enabled = !busy, onClick = {
                    runOperation {
                        inventory = media.classificationInventory()
                        val batches = repository.inventoryBatches(inventory)
                        if (batches.isEmpty()) message = "没有可验证的视频。" else fingerprintDialog = batches
                    }
                }) { Text("导出指纹清单") }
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

    hashing?.let { job ->
        AlertDialog(onDismissRequest = { job.cancel() }, title = { Text("正在计算视频指纹") },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { job.cancel() }) { Text("取消计算") } })
    }
    fingerprintDialog?.let { batches ->
        val batch = fingerprintBatch.toIntOrNull() ?: 0
        val selectedRows = batches.getOrNull(batch - 1)
        AlertDialog(onDismissRequest = { fingerprintDialog = null }, title = { Text("导出指纹清单") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("按路径、媒体标识排序，每批最多 50 个。将逐个完整读取本批视频，可能耗时、耗电。路径和 SHA-256 指纹可用于识别同一视频，属于敏感信息，请仅保存到可信位置。")
                    OutlinedTextField(fingerprintBatch, { value ->
                        if (value.length <= 9 && value.all { it in '0'..'9' }) fingerprintBatch = value
                    }, singleLine = true, label = { Text("批次号（1–${batches.size}）") }, isError = selectedRows == null)
                    if (selectedRows != null) {
                        val bytes = selectedRows.sumOf { it.stamp.size }
                        Text("本批 ${selectedRows.size} 个，共 ${android.text.format.Formatter.formatFileSize(LocalContext.current, bytes)}")
                        LazyColumn(Modifier.heightIn(max = 120.dp)) {
                            items(selectedRows) { Text(it.stamp.path, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }, confirmButton = {
                TextButton(enabled = selectedRows != null && !busy, onClick = {
                    fingerprintDialog = null
                    runOperation {
                        hashing = currentCoroutineContext().job
                        try {
                            val latest = media.classificationInventory()
                            inventory = latest
                            val data = repository.prepareFingerprintExport(latest, batch, checkNotNull(selectedRows))
                            currentCoroutineContext().ensureActive()
                            pendingExport = data
                            saveFingerprint.launch("pixscroll-fingerprints-$batch.json")
                        } catch (cancelled: CancellationException) {
                            pendingExport = null
                            throw cancelled
                        } catch (failure: Exception) {
                            pendingExport = null
                            throw failure
                        } finally { hashing = null }
                    }
                }) { Text("确认读取") }
            }, dismissButton = { TextButton(onClick = { fingerprintDialog = null }) { Text("取消") } })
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
        val checks = report.contentChecks().size
        val canSave = report.matchedCount > 0 && report.capacityLimit == null
        AlertDialog(onDismissRequest = { if (!busy) preview = null }, title = { Text("导入预检") },
            text = {
                Text(buildString {
                    append("匹配 ${report.matchedCount} / ${report.totalCount}，未找到 ${report.unmatchedCount}，冲突 ${report.conflictCount}，重复 ${report.duplicateCount}。")
                    if (report.skippedCount > 0) append("未解码出画面 ${report.skippedCount} 条，已跳过并保留原结果。")
                    if (report.protectedVisualCount > 0) append("${report.protectedVisualCount} 条缺少完整画面分析，将保留已有视觉结果或人物组。")
                    if (report.capacityLimit != null) {
                        append("合并后超出容量：${report.capacityLimit.description}。无法保存，原有数据未变。")
                    } else if (canSave) {
                        append("仅更新匹配项，保留手动纠错。")
                        if (checks > 0) append("确认后将完整读取 $checks 个本机视频核对指纹；校验失败则整批不保存。")
                    }
                }, modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(enabled = !busy && canSave, onClick = {
                preview = null
                runOperation {
                    val latest = media.classificationInventory()
                    inventory = latest
                    if (checks > 0) hashing = currentCoroutineContext().job
                    val applied = try {
                        repository.applyImport(report, latest) {
                            hashing = null
                            media.classificationInventory().also { inventory = it }
                        }
                    } finally { hashing = null }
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
                            TextButton(enabled = !busy, onClick = {
                                runOperation {
                                    if (repository.reviewOpenLabel(item, label, null) &&
                                        !editingAccepted && editingOpen == label
                                    ) {
                                        editingOpen = null
                                        openName = ""
                                    }
                                }
                            }) { Text("拒绝") }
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
    capacityError?.let { reason ->
        AlertDialog(onDismissRequest = { capacityError = null }, title = { Text("分类存档容量已达上限") },
            text = { Text("$reason。本次操作未完成，原有数据未变。") },
            confirmButton = { TextButton(onClick = { capacityError = null }) { Text("知道了") } })
    }
    backupDestination?.let { destination ->
        ClassificationBackupPasswordDialog(
            creating = true,
            onDismiss = { backupDestination = null },
            onConfirm = { password ->
                backupDestination = null
                if (busy) {
                    password.fill('\u0000')
                } else {
                    runOperation(
                        failureMessage = "导出失败：目标文件可能已有内容，或位置不可写、空间不足。本机分类记录未变；所选位置可能留下空文件或不完整文件，请换新文件重试。",
                        backupLabel = "正在创建并写入加密备份",
                    ) {
                        try {
                            withContext(Dispatchers.IO) {
                                val archive = File.createTempFile("pixscroll-backup-", ".pxbackup", context.cacheDir)
                                try {
                                    archive.outputStream().use { output -> repository.exportBackup(output, password) }
                                    currentCoroutineContext().ensureActive()
                                    writeClassificationBackupToEmptyDocument(resolver, destination, archive)
                                } finally {
                                    archive.delete()
                                }
                            }
                            message = "加密备份已导出。请另存密码，清除数据前用「恢复备份」预检核对。"
                        } finally {
                            password.fill('\u0000')
                        }
                    }
                }
            },
        )
    }
    restoreSource?.let { source ->
        ClassificationBackupPasswordDialog(
            creating = false,
            onDismiss = { restoreSource = null },
            onConfirm = { password ->
                restoreSource = null
                if (busy) {
                    password.fill('\u0000')
                } else {
                    runOperation(
                        failureMessage = "无法读取备份。请检查密码，或确认文件格式正确且未损坏；本机记录未变。",
                        backupLabel = "正在校验并生成恢复预检",
                    ) {
                        try {
                            restorePreview = withContext(Dispatchers.IO) {
                                val input = resolver.openInputStream(source) ?: error("Unavailable backup input")
                                input.use { repository.previewRestore(it, password) }
                            }
                        } finally {
                            password.fill('\u0000')
                        }
                    }
                }
            },
        )
    }
    restorePreview?.let { candidate ->
        ClassificationRestorePreviewDialog(
            preview = candidate,
            onDismiss = { restorePreview = null },
            onConfirm = {
                restorePreview = null
                if (!busy) runOperation(
                    failureMessage = "恢复失败：本机记录已变化、超出容量，或无法保存；原有数据未变，请重新预检。",
                    backupLabel = "正在补充本机分类记录",
                ) {
                    val applied = repository.applyRestore(candidate)
                    if (applied) {
                        clearRestoredUi()
                        message = "已补充 ${candidate.addedCount} 行；本机已有记录未被覆盖。"
                    } else {
                        message = "本机记录在预检后已变化，或没有可补充的行；本次未写入，请重新预检。"
                    }
                }
            },
        )
    }
    backupWorking?.let { label -> ClassificationBackupProgressDialog(label) }
}
