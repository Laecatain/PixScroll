package com.example.reader.ui.classification

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.example.reader.data.classification.ClassificationRestorePreview
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Takes ownership of the password array passed to [onConfirm]. The caller must clear it in a
 * finally block. Fields are deliberately not saveable and there is no reveal action. The dialog
 * is shown only after the system file picker has returned, so a password is not held while that
 * other activity is in front.
 */
@Composable
internal fun ClassificationBackupPasswordDialog(
    creating: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (CharArray) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun dismiss() {
        password = ""
        repeated = ""
        error = null
        onDismiss()
    }

    fun submit() {
        val issue = backupPasswordIssue(password) ?: if (creating && password != repeated) {
            "两次输入的密码不一致。"
        } else {
            null
        }
        if (issue != null) {
            error = issue
            return
        }
        val owned = password.toCharArray()
        password = ""
        repeated = ""
        error = null
        try {
            onConfirm(owned)
        } catch (failure: Throwable) {
            owned.fill('\u0000')
            throw failure
        }
    }

    AlertDialog(
        onDismissRequest = { dismiss() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (creating) "设置备份密码" else "输入备份密码") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    if (creating) {
                        "备份只含分类标签、匿名人物组、开放标签决定、纠正记录及相关媒体标识，不含视频。请使用独立密码并妥善记住；密码不会保存，忘记后无法解密。"
                    } else {
                        "仅从你自己创建且可信的备份恢复；补充的纠错记录可能改变已有视频的标签显示或人物组归属。输入创建此备份时的密码，密码只用于本次解密，不会保存；先预检，确认后才会补充本机记录。"
                    },
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; error = null },
                    label = { Text("备份密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (creating) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = repeated,
                        onValueChange = { repeated = it; error = null },
                        label = { Text("再次输入密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("12–256 个字符，不能全为空白；两次输入须一致。", style = MaterialTheme.typography.bodySmall)
                }
                error?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = password.isNotEmpty() && (!creating || repeated.isNotEmpty()),
                onClick = { submit() },
            ) { Text(if (creating) "开始导出" else "校验备份") }
        },
        dismissButton = { TextButton(onClick = { dismiss() }) { Text("取消") } },
    )
}

@Composable
internal fun ClassificationRestorePreviewDialog(
    preview: ClassificationRestorePreview,
    onBackupFirst: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("恢复预检") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("备份存档 v${preview.archiveSchemaVersion} · 视频分类 ${preview.videoCount} 行，固定标签纠正 ${preview.correctionCount} 行，人物组纠正 ${preview.personCorrectionCount} 行，开放标签决定 ${preview.decisionCount} 行。")
                if (preview.addedLabelCount > 0) {
                    Text("将补入 ${preview.addedLabelCount} 个手动标签。视频重新匹配后，可在「纠正标签」中查看和修改。")
                }
                if (preview.upgradesStorage) {
                    Text("恢复将把本机标签存档升级到 v2，旧版无法读取。建议先导出当前备份，再重新预检。", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = onBackupFirst) { Text("先导出当前备份") }
                }
                if (preview.merged.schemaVersion == 2) {
                    Text("恢复旧备份只会补充缺少的记录，不会将存档降回 v1。")
                }
                Spacer(Modifier.height(8.dp))
                Text("四表合计：可补充 ${preview.addedCount} 行，已有且相同 ${preview.unchangedCount} 行，与本机不同 ${preview.conflictCount} 行。")
                if (preview.conflictCount > 0) {
                    Text(
                        "与本机不同的 ${preview.conflictCount} 行会跳过，保留本机版本，不覆盖也不自动合并。",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("只补充本机缺少的行，按原视频标识完整匹配，不重新绑定视频。孤立纠正及显式空人物组覆盖按备份保留；本机已有记录（包括冲突）不改动。仅恢复可信备份；补充的纠错可能改变已有视频的标签显示或人物组归属。")
                if (preview.addedCount == 0) {
                    Text("没有可补充的记录，本机数据不会改变。")
                } else {
                    Text("确认后才会写入；若本机记录在确认前已变化，或超出容量，本次不会保存，需要重新预检。")
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "恢复不会改动视频或缩略图，也不会整份替换本机分类存档。仅备份文件加密，本机保存的分类数据仍未加密。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            if (preview.addedCount > 0) {
                TextButton(onClick = onConfirm) {
                    Text(if (preview.upgradesStorage) "升级并补充 ${preview.addedCount} 行" else "补充 ${preview.addedCount} 行")
                }
            } else {
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
        dismissButton = {
            if (preview.addedCount > 0) TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** The progress dialog intentionally has no cancel action while a backup operation is in flight. */
@Composable
internal fun ClassificationBackupProgressDialog(label: String) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("正在处理备份") },
        text = {
            Column {
                Text(label)
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {},
    )
}

internal fun newClassificationBackupName(): String {
    val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    return "pixscroll-backup-$timestamp.pxbackup"
}

/**
 * Writes a complete archive without opening a second, potentially truncating stream. DocumentsUI
 * offers no portable exclusive-create API: only accept the returned document when this same "rw"
 * descriptor reports exactly zero bytes. No delete, rename or truncate fallback is attempted. If
 * the provider cannot supply "rw" or the size, the operation fails. Call this off the main thread.
 */
internal fun writeClassificationBackupToEmptyDocument(
    resolver: ContentResolver,
    uri: Uri,
    archive: File,
) {
    val descriptor = resolver.openFileDescriptor(uri, "rw") ?: error("Unavailable backup destination")
    var streamOwnsDescriptor = false
    try {
        check(descriptor.statSize == 0L) { "Backup destination is not empty" }
        val output = ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
        streamOwnsDescriptor = true
        output.use { target ->
            archive.inputStream().use { input -> input.copyTo(target) }
            target.flush()
            target.fd.sync()
        }
    } finally {
        // AutoCloseOutputStream is the sole owner when it was created. Never close twice.
        if (!streamOwnsDescriptor) descriptor.close()
    }
}

/** Mirrors the v1 password syntax so obvious input errors do not enter PBKDF2 or get trimmed. */
private fun backupPasswordIssue(password: String): String? {
    if (password.length !in 12..256) return "密码需为 12–256 个字符。"
    if (password.all { it.isWhitespace() }) return "密码不能全为空白。"
    var index = 0
    while (index < password.length) {
        val character = password[index++]
        if (character == '\u0000') return "密码不能包含 NUL 字符。"
        if (character.isLowSurrogate()) return "密码中包含无效的 Unicode 字符。"
        if (character.isHighSurrogate() && (index >= password.length || !password[index++].isLowSurrogate())) {
            return "密码中包含无效的 Unicode 字符。"
        }
    }
    return null
}
