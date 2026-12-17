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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.reader.data.classification.ClassificationCapacityException
import com.example.reader.data.classification.ClassificationImportPreview
import com.example.reader.data.classification.ImportContentException
import com.example.reader.data.classification.contentChecks
import com.example.reader.data.classification.openLabelKey
import com.example.reader.data.classification.ClassificationLabel
import com.example.reader.data.classification.ClassificationRepository
import com.example.reader.data.classification.ClassificationRestorePreview
import com.example.reader.data.classification.PersonGroup
import com.example.reader.data.classification.PersonGroupEdit
import com.example.reader.data.classification.PersonGroupPreview
import com.example.reader.data.classification.VideoIdentity
import com.example.reader.data.classification.inventoryRow
import com.example.reader.data.classification.verifiedItem
import com.example.reader.data.model.MediaItem
import com.example.reader.data.repository.MediaRepository
import com.example.reader.util.PermissionHelper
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
    onPlay: suspend (Uri) -> Unit,
) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    val saved by repository.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember { mutableStateOf(false) }
    var inventory by remember { mutableStateOf(emptyList<MediaItem>()) }
    var directoryHints by remember { mutableStateOf(emptyMap<String, String>()) }
    var inventoryUnavailable by remember { mutableStateOf(false) }
    var inventoryVersion by remember { mutableLongStateOf(0L) }
    var needsRefresh by remember { mutableStateOf(true) }
    var savedLoaded by remember(repository) { mutableStateOf(false) }
    var mediaAction by remember { mutableStateOf<Job?>(null) }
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
    var selectedPeopleVideos by remember { mutableStateOf(emptySet<VideoIdentity>()) }
    var mergingWith by remember { mutableStateOf<PersonGroup?>(null) }
    var groupPreview by remember { mutableStateOf<PersonGroupPreview?>(null) }
    var selectedOpenLabels by remember { mutableStateOf(emptySet<String>()) }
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

    // Selected names can keep a chip visible even after its last classification is gone.
    fun clearTagSelections() {
        query = ""
        groupPreview = null
        selected = emptySet()
        group = null
        correctingPeople = false
        selectedPeopleVideos = emptySet()
        mergingWith = null
        selectedOpenLabels = emptySet()
        editing = null
        reviewingOpen = false
    }

    fun clearRestoredUi() {
        preview = null
        pendingExport = null
        fingerprintDialog = null
        hashing = null
        fingerprintBatch = "1"
        clearTagSelections()
        reset = false
        capacityError = null
        restorePreview = null
        restoreSource = null
        backupDestination = null
    }

    fun clearInventory() {
        inventory = emptyList()
        directoryHints = emptyMap()
        groupPreview = null
        selectedPeopleVideos = emptySet()
        mergingWith = null
        fingerprintDialog = null
    }

    fun invalidateInventory() {
        inventoryVersion++
        if ((mediaAction != null || groupPreview != null) && resumed) message = "媒体库已变化，请核对最新结果后重试。"
        mediaAction?.cancel()
        clearInventory()
        needsRefresh = true
    }

    // Cancel only the actions tied to a displayed video. Document pickers intentionally
    // leave the page, and their callbacks still need the pending export or backup state.
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE -> {
                    resumed = false
                    invalidateInventory()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(media) { media.mediaStoreChanges.collect { invalidateInventory() } }

    suspend fun refreshInventory(loadSaved: Boolean = false): List<MediaItem> {
        val version = inventoryVersion
        try {
            // Exporting a media inventory must still work if the classification store is unreadable.
            if (loadSaved) {
                repository.load()
                savedLoaded = true
            }
            val latest = media.classificationInventory()
            val previous = inventory
            val oldHints = directoryHints
            val hints = withContext(Dispatchers.Default) {
                if (latest == previous) oldHints else disambiguatedVideoNames(latest.map { it.folderPath })
            }
            currentCoroutineContext().ensureActive()
            check(version == inventoryVersion)
            directoryHints = hints
            inventoryUnavailable = false
            inventory = latest
            // A picker result can arrive before the initial load after recreation.
            needsRefresh = !savedLoaded
            return latest
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (version == inventoryVersion) {
                clearInventory()
                inventoryUnavailable = true
                needsRefresh = false
            }
            throw failure
        }
    }

    // A background refresh never acquires the operation slot needed by a picker result.
    LaunchedEffect(media, repository, resumed, inventoryVersion, busy, editing) {
        if (!resumed || !needsRefresh || busy || editing != null) return@LaunchedEffect
        try {
            refreshInventory(loadSaved = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (message == null) message = "无法读取视频或分类记录，请检查权限后刷新。"
        }
    }

    fun runMediaAction(block: suspend (List<MediaItem>) -> Unit) {
        val version = inventoryVersion
        runOperation {
            if (!resumed || version != inventoryVersion) return@runOperation
            mediaAction = currentCoroutineContext().job
            try {
                block(refreshInventory())
            } finally {
                mediaAction = null
            }
        }
    }

    fun runPeopleAction(block: suspend (List<InventoryRow>) -> Unit) = runMediaAction { latest ->
        block(withContext(Dispatchers.Default) { latest.map(MediaItem::inventoryRow) })
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri?.scheme == ContentResolver.SCHEME_CONTENT) runOperation {
            val latest = refreshInventory()
            val count = withContext(Dispatchers.IO) {
                val output = resolver.openOutputStream(uri, "wt") ?: error("Unavailable output")
                output.use { repository.exportInventory(it, latest) }
            }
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
            val latest = refreshInventory()
            preview = withContext(Dispatchers.IO) {
                val input = resolver.openInputStream(uri) ?: error("Unavailable input")
                input.use { repository.previewImport(it, latest) }
            }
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
        rows.flatMap { saved.openLabelsFor(it.second.identity) }.sorted().associateBy(::openLabelKey)
    }
    val visible = remember(rows, saved, selected, selectedOpenLabels, group, query) {
        filterClassificationRows(rows, saved, selected, selectedOpenLabels, group, query)
    }
    val filterCount = selected.size + selectedOpenLabels.size +
        (if (group == null) 0 else 1) + (if (query.isBlank()) 0 else 1)

    fun prepareGroupEdit(edit: PersonGroupEdit) {
        val version = inventoryVersion
        val base = saved
        val snapshot = inventory
        runOperation {
            val plan = withContext(Dispatchers.Default) {
                PersonGroupPreview.prepare(base, edit, snapshot.map(MediaItem::inventoryRow),
                    visible.mapTo(hashSetOf()) { it.second.identity })
            }
            if (!resumed || version != inventoryVersion || base !== repository.state.value) {
                message = "视频或分组已变化，请重新选择。"
            } else if (plan == null) {
                message = if (edit is PersonGroupEdit.Split) "请选择组内一部分视频，并确认视频仍可访问。"
                    else "无法核验分组成员，请刷新后重新选择。"
            } else groupPreview = plan
        }
    }

    val listState = rememberLazyListState()
    val awayFromTop by remember { derivedStateOf {
        listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
    } }
    Scaffold(topBar = {
        Column {
            TopAppBar(title = { Text("视频标签实验") }, navigationIcon = {
                TextButton(onClick = onBack) { Text("返回") }
            }, actions = {
                if (awayFromTop) TextButton(onClick = { scope.launch { listState.scrollToItem(0) } }) {
                    Text(if (correctingPeople) "回到纠错" else "回到筛选")
                }
            })
            if (busy || needsRefresh && editing == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { Text(it, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall) }
        }
    }) { padding ->
        LazyColumn(Modifier.padding(padding).padding(horizontal = 12.dp).fillMaxSize(), state = listState) {
            item {
                Column {
                    Text("清单含可见视频的文件名、路径和标识。加密备份包含全部本机分类及失联视频纠错。请保存到可信位置。",
                        style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton(enabled = !busy, onClick = { saveBackup.launch(newClassificationBackupName()) }) { Text("导出备份") }
                        TextButton(enabled = !busy, onClick = { openBackup.launch(arrayOf("*/*")) }) { Text("恢复备份") }
                        TextButton(enabled = !busy, onClick = { export.launch("pixscroll-videos.json") }) { Text("导出清单") }
                        TextButton(enabled = !busy, onClick = {
                            runOperation {
                                val batches = repository.inventoryBatches(refreshInventory())
                                if (batches.isEmpty()) message = "没有可验证的视频。" else fingerprintDialog = batches
                            }
                        }) { Text("导出指纹清单") }
                        TextButton(enabled = !busy, onClick = { import.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) { Text("预检结果") }
                        TextButton(enabled = !busy, onClick = { runOperation { refreshInventory(loadSaved = true) } }) { Text("刷新") }
                        TextButton(enabled = !busy, onClick = { reset = true }) { Text("清除数据") }
                    }
                    OutlinedTextField(query, { query = it }, label = { Text("按文件名筛选") }, enabled = !busy, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    if (labels.isNotEmpty() || selected.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("固定  ", style = MaterialTheme.typography.labelMedium)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items((labels + selected).distinct()) { label ->
                                    FilterChip(label in selected, { selected = if (label in selected) selected - label else selected + label },
                                        { Text(label.displayName) }, enabled = !busy)
                                }
                            }
                        }
                    }
                    if (openLabels.isNotEmpty() || selectedOpenLabels.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("开放  ", style = MaterialTheme.typography.labelMedium)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items((openLabels.keys + selectedOpenLabels).toList()) { label ->
                                    FilterChip(label in selectedOpenLabels, {
                                        selectedOpenLabels = if (label in selectedOpenLabels) selectedOpenLabels - label else selectedOpenLabels + label
                                    }, { Text(openLabels[label] ?: label) }, enabled = !busy)
                                }
                            }
                        }
                    }
                    if (groups.isNotEmpty() || group != null) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(groups + listOfNotNull(group).filterNot { it in groups }) { candidate ->
                                FilterChip(group == candidate, {
                                    group = candidate.takeUnless { it == group }
                                    correctingPeople = false
                                    selectedPeopleVideos = emptySet()
                                    mergingWith = null
                                },
                                    { Text(candidate.caption()) }, enabled = !busy)
                            }
                        }
                    }
                    group?.let { current ->
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            TextButton(enabled = !busy, onClick = { correctingPeople = !correctingPeople; selectedPeopleVideos = emptySet() }) {
                                Text(if (correctingPeople) "结束纠错" else "人物组纠错")
                            }
                            if (correctingPeople) {
                                // Changing a filter can hide previously checked rows. Never move hidden videos.
                                val canSplit = selectedPeopleVideos.isNotEmpty() && visible.any { (_, classification) ->
                                    classification.identity in selectedPeopleVideos
                                }
                                TextButton(enabled = !busy && canSplit, onClick = {
                                    val itemsToMove = visible.mapNotNullTo(hashSetOf()) { (_, classification) ->
                                        classification.identity.takeIf { it in selectedPeopleVideos }
                                    }
                                    prepareGroupEdit(PersonGroupEdit.Split(current, itemsToMove))
                                }) { Text("拆分所选") }
                                TextButton(enabled = !busy && groups.any { it != current }, onClick = { mergingWith = current }) { Text("合并到新组") }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("已分类视频  ${visible.size} / ${rows.size}", style = MaterialTheme.typography.titleSmall)
                            Text(if (filterCount > 0) "同时满足 $filterCount 项筛选条件" else "自动标签及匿名人物组仅供参考",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (filterCount > 0 || query.isNotEmpty()) {
                            TextButton(enabled = !busy, onClick = { clearTagSelections() }) { Text("清除筛选") }
                        }
                    }
                    if (visible.isEmpty() && !busy && !needsRefresh) {
                        Text(classificationEmptyMessage(inventoryUnavailable, PermissionHelper.hasVideoPermission(context),
                            inventory.isNotEmpty(), saved.classifications.isNotEmpty(), rows.isNotEmpty()),
                            modifier = Modifier.padding(vertical = 12.dp))
                    }
                }
            }
            items(visible) { (item, classification) ->
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    VideoReviewHeading(item.name, directoryHints[item.folderPath])
                    val manual = saved.addedLabelsFor(item)
                    val imported = saved.classifications[classification.identity.mediaKey]?.labels.orEmpty()
                    val fixed = classification.labels.map { label ->
                        when {
                            manual.isEmpty() -> label.displayName
                            label !in manual -> "${label.displayName}（自动）"
                            label in imported -> "${label.displayName}（自动＋手动）"
                            else -> "${label.displayName}（手动）"
                        }
                    }
                    val open = saved.openLabelsFor(classification.identity)
                    if (fixed.isNotEmpty()) {
                        val title = if (manual.isEmpty()) "固定（自动）" else "固定"
                        Text("$title  ${fixed.joinToString(" · ")}")
                    }
                    if (open.isNotEmpty()) Text("开放（已接受）  ${open.joinToString(" · ")}")
                    if (fixed.isEmpty() && open.isEmpty()) Text("暂无生效标签", style = MaterialTheme.typography.bodySmall)
                    if (correctingPeople && group != null && item.uri != null) {
                        val identity = classification.identity
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Checkbox(identity in selectedPeopleVideos, { checked ->
                                selectedPeopleVideos = if (checked) selectedPeopleVideos + identity else selectedPeopleVideos - identity
                            }, enabled = !busy)
                            TextButton(enabled = !busy, onClick = {
                                val currentGroup = group ?: return@TextButton
                                prepareGroupEdit(PersonGroupEdit.Remove(currentGroup, identity))
                            }) { Text("移出当前组") }
                        }
                    }
                    Row {
                        TextButton(enabled = !busy && item.uri != null, onClick = {
                            runMediaAction { latest ->
                                val uri = withContext(Dispatchers.Default) {
                                    classification.identity.verifiedItem(latest, MediaItem::inventoryRow)?.uri
                                }
                                currentCoroutineContext().ensureActive()
                                if (uri != null && resumed) onPlay(uri)
                                else message = "视频已变化或无法核验，未播放。"
                            }
                        }) { Text("播放") }
                        TextButton(enabled = !busy, onClick = { editing = item; reviewingOpen = false }) {
                            val pending = saved.pendingOpenLabelsFor(classification.identity).size
                            Text(if (pending > 0) "纠正标签 · $pending 个开放候选" else "纠正标签")
                        }
                    }
                }
                HorizontalDivider()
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
                            items(selectedRows) { Text(safeVideoName(it.stamp.path), style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }, confirmButton = {
                TextButton(enabled = selectedRows != null && !busy, onClick = {
                    fingerprintDialog = null
                    runMediaAction { latest ->
                        hashing = currentCoroutineContext().job
                        try {
                            val data = repository.prepareFingerprintExport(latest, batch, checkNotNull(selectedRows))
                            currentCoroutineContext().ensureActive()
                            mediaAction = null // The picker itself pauses this page.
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
            text = { Text("将清除本机所有分类、手动补标、标签排除、人物组及纠正记录、开放标签决定。此操作无法撤销。视频和已导出的文件会保留。") },
            confirmButton = { TextButton(onClick = {
                reset = false
                runOperation {
                    repository.clearClassifications(resetCorrections = true)
                    clearTagSelections()
                    message = "已清除标签数据。"
                }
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
                        if (report.reviewVisualLabelCount > 0) {
                            append("\n自动结果含 ${report.reviewVisualLabelCount} 个待复核的固定画面标签。")
                            append("它们会参与筛选，已手动排除的除外。\n")
                        }
                        append("仅更新匹配项，保留手动纠错。")
                        if (checks > 0) append("确认后将完整读取 $checks 个本机视频核对指纹；校验失败则整批不保存。")
                    }
                }, modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(enabled = !busy && canSave, onClick = {
                preview = null
                runMediaAction { latest ->
                    if (checks > 0) hashing = currentCoroutineContext().job
                    val applied = try {
                        repository.applyImport(report, latest) {
                            hashing = null
                            refreshInventory()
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
                        prepareGroupEdit(PersonGroupEdit.Merge(source, target))
                    }) { Text(target.caption()) }
                }
            } }, confirmButton = { TextButton(onClick = { mergingWith = null }) { Text("取消") } })
    }
    groupPreview?.let { plan ->
        PersonGroupConfirmation(plan, directoryHints, onCancel = { groupPreview = null }) {
            if (groupPreview !== plan || busy) return@PersonGroupConfirmation
            groupPreview = null
            runPeopleAction { latest ->
                if (repository.applyPersonGroupEdit(plan, latest)) {
                    selectedPeopleVideos = emptySet()
                    if (plan.edit !is PersonGroupEdit.Remove) {
                        group = null
                        correctingPeople = false
                    }
                    message = when (plan.edit) {
                        is PersonGroupEdit.Remove -> "已移出人物组。"
                        is PersonGroupEdit.Merge -> "已合并为本机人物组。"
                        is PersonGroupEdit.Split -> "已拆分为两个本机人物组。"
                    }
                } else message = "分组成员或分类记录已变化，未保存。请重新选择。"
            }
        }
    }
    editing?.let { item ->
        val hint = remember(item) { directoryHints[item.folderPath] }
        val onEditorInventory: (List<MediaItem>) -> Unit = { latest ->
            // Never publish a changed file list with the previous list's directory hints.
            if (inventory != latest) {
                clearInventory()
                needsRefresh = true
            }
        }
        val unavailable = {
            reviewingOpen = false
            editing = null
            selectedOpenLabels = emptySet()
            group = null
            selectedPeopleVideos = emptySet()
            correctingPeople = false
            message = "视频、权限或标签状态可能已变化，请刷新后重新打开。"
        }
        if (reviewingOpen) {
            OpenLabelReviewDialog(
                item, repository, media,
                directoryHint = hint,
                onInventory = onEditorInventory,
                onBack = { reviewingOpen = false },
                onUnavailable = unavailable,
            )
        } else {
            key(item, repository, media) {
                FixedLabelReviewDialog(
                    item, repository, media, selected,
                    directoryHint = hint,
                    onInventory = onEditorInventory,
                    onOpenLabels = { reviewingOpen = true },
                    onBackupFirst = {
                        editing = null
                        saveBackup.launch(newClassificationBackupName())
                    },
                    onDismiss = { editing = null },
                    onUnavailable = unavailable,
                )
            }
        }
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
            onBackupFirst = {
                restorePreview = null
                saveBackup.launch(newClassificationBackupName())
            },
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
