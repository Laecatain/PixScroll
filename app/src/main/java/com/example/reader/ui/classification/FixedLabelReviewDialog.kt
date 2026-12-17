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
import com.example.reader.data.classification.ClassificationLabel
import com.example.reader.data.classification.ClassificationRepository
import com.example.reader.data.classification.FixedLabelAction
import com.example.reader.data.classification.FixedLabelAction.*
import com.example.reader.data.classification.FixedLabelReview
import com.example.reader.data.classification.inventoryRow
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

@Composable
internal fun FixedLabelReviewDialog(
    item: MediaItem,
    repository: ClassificationRepository,
    media: MediaRepository,
    selected: Set<ClassificationLabel>,
    onInventory: (List<MediaItem>) -> Unit,
    onOpenLabels: () -> Unit,
    onBackupFirst: () -> Unit,
    onDismiss: () -> Unit,
    onUnavailable: () -> Unit,
    directoryHint: String? = null,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var review by remember { mutableStateOf<FixedLabelReview?>(null) }
    var pending by remember { mutableStateOf<FixedLabelAction?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var failure by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var work by remember { mutableStateOf<Job?>(null) }
    var closed by remember { mutableStateOf(false) }

    fun close() {
        closed = true
        review?.close()
        work?.cancel()
    }

    fun invalidate() {
        if (closed) return
        close()
        onInventory(emptyList())
        onUnavailable()
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) invalidate()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            close()
        }
    }

    suspend fun freshInventory(): List<MediaItem>? {
        if (closed) return null
        return try {
            media.classificationInventory()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            invalidate()
            null
        }
    }

    // A change elsewhere in MediaStore should not discard a valid undo.
    LaunchedEffect(media) {
        media.mediaStoreChanges.collect {
            val latest = freshInventory() ?: return@collect
            val stillVisible = withContext(Dispatchers.Default) {
                val identity = item.videoIdentity()
                identity != null && latest.singleOrNull { it.uri == item.uri }?.videoIdentity() == identity
            }
            if (!stillVisible) invalidate()
        }
    }

    // Refresh the full visible inventory, even if an edit removed this video from the filter.
    suspend fun perform(current: FixedLabelReview?, action: FixedLabelAction?, upgrade: Boolean = false) {
        if (closed) return
        work = currentCoroutineContext().job
        failure = null
        notice = null
        try {
            val latest = freshInventory() ?: return
            val rows = withContext(Dispatchers.Default) {
                val context = currentCoroutineContext()
                latest.map { context.ensureActive(); it.inventoryRow() }
            }
            currentCoroutineContext().ensureActive()
            if (closed) return
            onInventory(latest)
            val next = if (current == null) {
                item.videoIdentity()?.let { repository.fixedLabelReview(it, rows) }
            } else {
                repository.changeFixedLabel(current, checkNotNull(action), rows, confirmUpgrade = upgrade)
            }
            if (next == null) {
                close()
                onUnavailable()
                return
            }
            review = next
            choosing = false
            pending = null
            if (action != null) notice = when {
                action == Undo -> "已撤销上一次修改。"
                upgrade -> "已升级存档并保存补标。"
                else -> "已保存。"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: ClassificationCapacityException) {
            failure = e.limit.description + "，本次未保存。"
        } catch (_: Exception) {
            if (current == null) invalidate() else failure = "保存失败，原有标签未变。请检查可用空间后重试。"
        } finally {
            work = null
            busy = false
        }
    }
    LaunchedEffect(Unit) { perform(null, null) }

    val current = review
    val action = pending
    fun submit(change: FixedLabelAction, confirmed: Boolean = false) {
        if (busy || closed || current == null || current !== review) return
        if (confirmed && pending !== change || !confirmed && pending != null) return
        failure = null
        if (!confirmed && current.needsConfirmation(change)) {
            pending = change
            return
        }
        busy = true
        val upgrade = confirmed && change is Add && current.requiresUpgrade
        scope.launch { perform(current, change, upgrade) }
    }
    fun back() {
        if (busy || closed) return
        failure = null
        when {
            pending != null -> pending = null
            choosing -> choosing = false
            else -> { close(); onDismiss() }
        }
    }
    if (current != null && action != null) {
        ConfirmFixedChange(current, action, busy, failure, ::back, directoryHint,
            onBackup = {
                if (!busy && !closed && pending === action) {
                    close()
                    onBackupFirst()
                }
            },
            onConfirm = { submit(action, confirmed = true) })
        return
    }

    AlertDialog(
        onDismissRequest = ::back,
        title = { Text(if (choosing) "补充固定标签" else "纠正标签") },
        text = {
            Column {
                VideoReviewHeading(item.name, directoryHint)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (current != null) {
                    if (!current.effective.containsAll(selected)) {
                        Text(if (current.canUndo) "此视频已移出当前筛选结果，可撤销本次修改。"
                            else "此视频不符合当前筛选条件。可关闭后取消筛选。")
                    } else if (!choosing) {
                        notice?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                    }
                    key(choosing) {
                        LazyColumn(Modifier.heightIn(max = 360.dp)) {
                            if (choosing) {
                                item { Text("选择一项，确认后只对当前视频生效。") }
                                items(current.availableToAdd.toList()) { label ->
                                    val suffix = if (label in current.excluded) "（将取消排除）" else ""
                                    TextButton(enabled = !busy, onClick = { submit(Add(label)) }) {
                                        Text(label.displayName + suffix)
                                    }
                                }
                            } else {
                                item {
                                    TextButton(enabled = !busy && current.availableToAdd.isNotEmpty(),
                                        onClick = { failure = null; choosing = true }) {
                                        Text(if (current.availableToAdd.isEmpty()) "暂无可补充的内容形态" else "补充固定标签")
                                    }
                                    TextButton(enabled = !busy, onClick = {
                                        if (!busy && !closed && pending == null) {
                                            close()
                                            onOpenLabels()
                                        }
                                    }) {
                                        Text("查看开放标签候选与已接受标签")
                                    }
                                }
                                items((current.effective + current.excluded).sortedBy { it.displayName }) { label ->
                                    FixedLabelRow(current, label, busy) { submit(it) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = ::back) {
            Text(if (choosing) "返回" else "完成")
        } },
        dismissButton = {
            if (!choosing && current?.canUndo == true) {
                TextButton(enabled = !busy, onClick = { submit(Undo) }) { Text("撤销本次") }
            }
        },
    )
}

@Composable
private fun FixedLabelRow(
    review: FixedLabelReview, label: ClassificationLabel, busy: Boolean, submit: (FixedLabelAction) -> Unit,
) {
    val imported = label in review.imported
    val added = label in review.added
    val excluded = label in review.excluded
    val source = when {
        excluded -> if (imported) "已排除" else "已排除，当前未命中"
        added -> if (imported) "自动＋手动" else "手动补充"
        else -> "自动"
    }
    HorizontalDivider()
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label.displayName, style = MaterialTheme.typography.titleSmall)
            Text(source, style = MaterialTheme.typography.bodySmall)
        }
        Column {
            if (added) TextButton(enabled = !busy, onClick = { submit(Remove(label)) }) {
                Text("移除补标")
            }
            if (excluded) TextButton(enabled = !busy, onClick = { submit(Restore(label)) }) {
                Text(if (imported) "恢复" else "取消排除")
            } else if (imported) TextButton(enabled = !busy, onClick = { submit(Exclude(label)) }) {
                Text(if (added) "移除并排除" else "排除")
            }
        }
    }
}

internal fun FixedLabelReview.needsConfirmation(action: FixedLabelAction): Boolean =
    action is Add || action is Remove || (action is Exclude && action.label in added) || removesRow(action)

@Composable
private fun ConfirmFixedChange(
    review: FixedLabelReview,
    action: FixedLabelAction,
    busy: Boolean,
    failure: String?,
    cancel: () -> Unit,
    directoryHint: String?,
    onBackup: () -> Unit,
    onConfirm: () -> Unit,
) {
    val upgrade = action is Add && review.requiresUpgrade
    val (button, effect) = when (action) {
        is Add -> {
            val verb = if (action.label in review.excluded) "取消排除并补充" else "补充"
            "保存" to "将为当前视频${verb}「${action.label.displayName}」。重新导入后仍会保留。"
        }
        is Remove -> "移除补标" to if (action.label in review.imported) {
            "移除手动补标后，自动命中的「${action.label.displayName}」仍会生效。"
        } else "移除「${action.label.displayName}」的手动补标。今后自动命中时仍会显示。"
        is Exclude -> "移除并排除" to "将移除「${action.label.displayName}」的手动补标，并排除同名自动标签。"
        is Restore -> "取消排除" to "取消对「${action.label.displayName}」的排除，跟随自动分类结果。"
        Undo -> "确认撤销" to "将恢复上次修改前的固定标签。"
    }
    AlertDialog(
        onDismissRequest = { if (!busy) cancel() },
        title = { Text(if (upgrade) "升级并保存补标？" else "确认修改") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VideoReviewHeading(review.identity.stamp.name, directoryHint)
            Text(effect)
            if (upgrade) {
                Text("首次补标会把存档升级到 v2，旧版无法读取。撤销补标不会降级。", color = MaterialTheme.colorScheme.error)
                Text("如需保留旧版存档，请先导出备份。导出后需重新选择补标。")
                TextButton(enabled = !busy, onClick = onBackup) { Text("先导出备份") }
            }
            if (review.removesRow(action)) {
                Text("这会移除该视频最后一条固定标签纠正。以后恢复旧备份时，可能重新带回旧决定。")
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(enabled = !busy, onClick = onConfirm) {
            Text(if (upgrade) "升级并保存" else button)
        } },
        dismissButton = { TextButton(enabled = !busy, onClick = cancel) { Text("取消") } },
    )
}
