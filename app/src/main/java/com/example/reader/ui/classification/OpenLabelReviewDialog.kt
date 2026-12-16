package com.example.reader.ui.classification

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.example.reader.data.classification.ClassificationCapacityException
import com.example.reader.data.classification.ClassificationRepository
import com.example.reader.data.classification.OpenLabelAction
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

    suspend fun perform(current: OpenLabelReview?, action: OpenLabelAction?) {
        if (stopped) return
        work = currentCoroutineContext().job
        error = null
        try {
            // Refresh independently of the filtered page. Never fall back to its stale inventory.
            val latest = try {
                media.classificationInventory()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                onInventory(emptyList())
                onUnavailable()
                return
            }
            currentCoroutineContext().ensureActive()
            if (stopped) return
            onInventory(latest)
            val rows = withContext(Dispatchers.Default) { latest.map(MediaItem::inventoryRow) }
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
        EditOpenLabelDialog(current, edit, busy, error, ::submit, ::cancelEdit)
        return
    }
    if (confirm != null) {
        val undo = confirm == OpenLabelAction.Undo
        AlertDialog(onDismissRequest = ::cancelEdit, title = { Text(if (undo) "撤销本次？" else "退回待审？") },
            text = { Column {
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
) {
    var name by remember(editor) { mutableStateOf(editor.source) }
    val normalized = normalizeOpenLabel(name)
    val key = openLabelKey(editor.source)
    val sources = review.decisions.filter { it.acceptedName?.let(::openLabelKey) == key }
    AlertDialog(onDismissRequest = cancel, title = { Text(if (editor.accepted) "编辑已接受标签" else "审核候选") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("原名：${editor.source}")
            if (editor.accepted && sources.size > 1) {
                Text("改名或移除会同时影响 ${sources.size} 条来源：${sources.joinToString("、") { it.candidate }}")
            }
            OutlinedTextField(name, { if (it.length <= 32) name = it }, enabled = !busy,
                label = { Text("标签名称") }, singleLine = true, isError = normalized == null)
            if (normalized == null) Text("请输入有效的标签名称。")
            else if (review.accepted.any { openLabelKey(it) == openLabelKey(normalized) } &&
                (!editor.accepted || openLabelKey(normalized) != key)
            ) Text("保存后将与同名的已接受标签合并。")
            if (editor.accepted) TextButton(enabled = !busy, onClick = {
                submit(OpenLabelAction.Edit(editor.source, null))
            }) { Text("移除") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(enabled = !busy && normalized != null, onClick = {
            val target = normalized ?: return@TextButton
            submit(if (editor.accepted) OpenLabelAction.Edit(editor.source, target)
                else OpenLabelAction.Review(editor.source, target))
        }) { Text("保存标签") } },
        dismissButton = { TextButton(enabled = !busy, onClick = cancel) { Text("取消") } })
}
