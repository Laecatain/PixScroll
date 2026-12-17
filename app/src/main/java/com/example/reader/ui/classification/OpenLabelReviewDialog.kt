package com.example.reader.ui.classification

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.reader.data.classification.ClassificationCapacityException
import com.example.reader.data.classification.ClassificationRepository
import com.example.reader.data.classification.InventoryRow
import com.example.reader.data.classification.OpenLabelAction
import com.example.reader.data.classification.OpenLabelLookup
import com.example.reader.data.classification.OpenLabelReview
import com.example.reader.data.classification.inventoryRow
import com.example.reader.data.classification.normalizeOpenLabel
import com.example.reader.data.classification.openLabelKey
import com.example.reader.data.classification.videoIdentity
import com.example.reader.data.model.MediaItem
import com.example.reader.data.repository.MediaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class LabelEditor(val source: String, val accepted: Boolean)

@Composable
internal fun OpenLabelReviewDialog(
    item: MediaItem,
    repository: ClassificationRepository,
    media: MediaRepository,
    onInventory: (List<MediaItem>) -> Unit,
    onBack: () -> Unit,
    onUnavailable: () -> Unit,
    directoryHint: String? = null,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var review by remember { mutableStateOf<OpenLabelReview?>(null) }
    var busy by remember { mutableStateOf(true) }
    var expanded by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<LabelEditor?>(null) }
    var confirmation by remember { mutableStateOf<OpenLabelAction?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var stopped by remember { mutableStateOf(false) }
    var work by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                stopped = true
                work?.cancel()
                review?.close()
                onInventory(emptyList())
                onUnavailable()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            review?.close()
            lifecycle.removeObserver(observer)
        }
    }

    // Refresh independently of the filtered page. Never fall back to its stale inventory.
    suspend fun freshRows(): List<InventoryRow>? {
        if (stopped) return null
        val latest = try {
            media.classificationInventory()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            onInventory(emptyList())
            onUnavailable()
            return null
        }
        currentCoroutineContext().ensureActive()
        if (stopped) return null
        onInventory(latest)
        return withContext(Dispatchers.Default) {
            val context = currentCoroutineContext()
            latest.map { context.ensureActive(); it.inventoryRow() }
        }
    }

    suspend fun perform(current: OpenLabelReview?, action: OpenLabelAction?) {
        if (stopped) return
        work = currentCoroutineContext().job
        error = null
        try {
            val rows = freshRows() ?: return
            val next = if (current == null) {
                item.videoIdentity()?.let { repository.openLabelReview(it, rows) }
            } else {
                repository.changeOpenLabel(current, checkNotNull(action), rows)
            }
            if (next == null) {
                onUnavailable()
                return
            }
            review = next
            editor = null
            confirmation = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (capacity: ClassificationCapacityException) {
            error = capacity.limit.description + "，本次未保存。"
        } catch (_: Exception) {
            if (current == null) onUnavailable() else error = "保存失败，原有决定未变。请检查可用空间后重试。"
        } finally {
            work = null
            busy = false
        }
    }
    LaunchedEffect(Unit) { perform(null, null) }

    fun submit(action: OpenLabelAction) {
        val current = review ?: return
        if (busy) return
        busy = true
        scope.launch { perform(current, action) }
    }
    fun cancelEdit() {
        if (busy) return
        editor = null
        confirmation = null
        error = null
    }

    val current = review
    val edit = editor
    val confirm = confirmation
    if (current != null && edit != null) {
        EditOpenLabelDialog(current, edit, busy, error, ::submit, ::cancelEdit, media, repository, directoryHint) {
            val job = currentCoroutineContext().job
            work = job
            try {
                val rows = freshRows() ?: return@EditOpenLabelDialog null
                repository.lookupOpenLabel(current, edit.source, rows).also {
                    if (it == null && !stopped) onUnavailable()
                }
            } finally {
                if (work === job) work = null
            }
        }
        return
    }
    if (confirm != null) {
        val undo = confirm == OpenLabelAction.Undo
        AlertDialog(onDismissRequest = ::cancelEdit, title = { Text(if (undo) "撤销本次？" else "退回待审？") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                VideoReviewHeading(item.name, directoryHint)
                Text("这会移除该视频最后一条开放标签决定。以后恢复旧备份时，可能重新带回该视频的决定。")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { TextButton(enabled = !busy, onClick = { submit(confirm) }) {
                Text(if (undo) "确认撤销" else "退回待审")
            } },
            dismissButton = { TextButton(enabled = !busy, onClick = ::cancelEdit) { Text("取消") } })
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onBack() },
        title = { Text("开放标签") },
        text = { Column {
            VideoReviewHeading(item.name, directoryHint)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (current != null) LazyColumn(Modifier.heightIn(max = 360.dp)) {
                item { Text("待审核（${current.pending.size}）", style = MaterialTheme.typography.titleSmall) }
                items(current.pending.sorted()) { label ->
                    Row {
                        TextButton(modifier = Modifier.weight(1f), enabled = !busy,
                            onClick = { editor = LabelEditor(label, false) }) { Text("审核：$label") }
                        TextButton(enabled = !busy, onClick = { submit(OpenLabelAction.Review(label, null)) }) { Text("拒绝") }
                    }
                }
                item { Text("已接受（${current.accepted.size}）", style = MaterialTheme.typography.titleSmall) }
                items(current.accepted.sorted()) { label ->
                    TextButton(enabled = !busy, onClick = { editor = LabelEditor(label, true) }) { Text("编辑：$label") }
                }
                if (current.decisions.isNotEmpty()) item {
                    TextButton(enabled = !busy, onClick = { expanded = !expanded }) {
                        Text("${if (expanded) "收起" else "查看"}已处理的候选（${current.decisions.size}）")
                    }
                }
                if (expanded) items(current.decisions.toList()) { decision ->
                    HorizontalDivider()
                    Text("${decision.candidate} → ${decision.acceptedName ?: "未采用"}")
                    if (current.canReopen(decision)) {
                        TextButton(enabled = !busy, onClick = {
                            val action = OpenLabelAction.Reopen(decision.candidate)
                            if (current.decisions.size == 1) confirmation = action else submit(action)
                        }) { Text("退回待审") }
                    } else {
                        Text("当前没有此候选", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        } },
        confirmButton = { TextButton(enabled = !busy, onClick = onBack) { Text("返回") } },
        dismissButton = {
            if (current?.canUndo == true) TextButton(enabled = !busy, onClick = {
                if (current.undoRemovesRow) confirmation = OpenLabelAction.Undo
                else submit(OpenLabelAction.Undo)
            }) { Text("撤销本次") }
        },
    )
}

@Composable
private fun EditOpenLabelDialog(
    review: OpenLabelReview,
    editor: LabelEditor,
    busy: Boolean,
    error: String?,
    submit: (OpenLabelAction) -> Unit,
    cancel: () -> Unit,
    media: MediaRepository,
    repository: ClassificationRepository,
    directoryHint: String?,
    lookup: suspend () -> OpenLabelLookup?,
) {
    var name by remember(editor) { mutableStateOf(editor.source) }
    val scope = rememberCoroutineScope()
    var result by remember(editor) { mutableStateOf<OpenLabelLookup?>(null) }
    var previousName by remember(editor) { mutableStateOf<String?>(null) }
    var request by remember(editor) { mutableStateOf<Job?>(null) }
    var notice by remember(editor) { mutableStateOf<String?>(null) }

    fun discardReference() {
        if (request == null && result == null) return
        result?.invalidate()
        request?.cancel()
        request = null
        previousName?.let { name = it }
        previousName = null
        result = null
        notice = "清单或标签已变化，请重新查看。"
    }

    if (!editor.accepted) {
        LaunchedEffect(editor, media) { media.mediaStoreChanges.collect { discardReference() } }
        LaunchedEffect(editor, repository) {
            var initial = true
            repository.state.collect {
                if (!initial) discardReference()
                initial = false
            }
        }
    }
    fun startLookup() {
        if (busy || request != null) return
        notice = null
        result = null
        request = scope.launch {
            val job = currentCoroutineContext().job
            try {
                val found = lookup()
                currentCoroutineContext().ensureActive()
                result = found
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = "暂时无法查询其他视频的用名。"
            } finally {
                if (request === job) request = null
            }
        }
    }
    val reference = result?.reference
    val displayedName = name
    val normalized = normalizeOpenLabel(displayedName)
    val key = openLabelKey(editor.source)
    val sources = review.decisions.filter { it.acceptedName?.let(::openLabelKey) == key }
    AlertDialog(onDismissRequest = cancel, title = { Text(if (editor.accepted) "编辑已接受标签" else "审核候选") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            VideoReviewHeading(review.identity.stamp.name, directoryHint)
            Text("原名：${editor.source}")
            if (editor.accepted && sources.size > 1) {
                Text("改名或移除会同时影响 ${sources.size} 条来源：${sources.joinToString("、") { it.candidate }}")
            }
            OutlinedTextField(displayedName, { value ->
                if (value.length <= 32 && value != name) {
                    name = value
                    previousName = null
                }
            }, enabled = !busy,
                label = { Text("标签名称") }, singleLine = true, isError = normalized == null)
            if (normalized == null) Text("请输入有效的标签名称。")
            else if (review.accepted.any { openLabelKey(it) == openLabelKey(normalized) } &&
                (!editor.accepted || openLabelKey(normalized) != key)
            ) Text("保存后将与同名的已接受标签合并。")
            if (!editor.accepted) {
                if (request != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在核对其他可见视频的用名…")
                    TextButton(onClick = {
                        request?.cancel()
                        request = null
                    }) { Text("停止查询") }
                } else if (reference != null) {
                    Text("另有 ${reference.count} 个可见视频把「${editor.source}」改成「${reference.name}」。")
                    TextButton(enabled = !busy, onClick = {
                        if (result?.reference !== reference) return@TextButton
                        if (previousName == null) {
                            previousName = name
                            name = reference.name
                        } else {
                            name = previousName ?: name
                            previousName = null
                        }
                    }) { Text(if (previousName == null) "填入此名称" else "恢复原输入") }
                } else {
                    if (result != null) Text("没有一致的改名参考。")
                    notice?.let { Text(it) }
                    TextButton(enabled = !busy, onClick = ::startLookup) { Text("查看其他视频的用名") }
                }
            }
            if (editor.accepted) TextButton(enabled = !busy, onClick = {
                submit(OpenLabelAction.Edit(editor.source, null))
            }) { Text("移除") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(enabled = !busy && request == null && normalized != null, onClick = {
            // Do not accept the fallback draft between an invalidation and the next frame.
            if (request != null || name != displayedName || result?.reference !== reference) return@TextButton
            val target = normalized ?: return@TextButton
            submit(if (editor.accepted) OpenLabelAction.Edit(editor.source, target)
                else OpenLabelAction.Review(editor.source, target, result.takeIf { previousName != null }))
        }) { Text("保存标签") } },
        dismissButton = { TextButton(enabled = !busy, onClick = cancel) { Text("取消") } })
}
