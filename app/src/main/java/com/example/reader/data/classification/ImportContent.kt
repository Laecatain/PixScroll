package com.example.reader.data.classification

import com.example.reader.data.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class ImportContentException internal constructor() : IllegalArgumentException("Video content could not be verified")

private val sha256Pattern = Regex("[0-9A-Fa-f]{64}")

internal fun reportSha256(value: String): String {
    if (!sha256Pattern.matches(value)) invalidClassification("Invalid video SHA-256")
    return value.lowercase()
}

internal fun checkReportDigests(phone: String?, desktop: String?) {
    if (phone != null && phone != desktop) invalidClassification("Missing or conflicting desktop SHA-256")
}

internal fun ClassificationImportPreview.contentChecks(): Map<VideoIdentity, String> = plan.contentChecks

/** Called only after explicit confirmation. A report cannot supply a path to open. */
internal suspend fun verifyImportContent(preview: ClassificationImportPreview, inventory: List<MediaItem>) {
    val checks = preview.contentChecks()
    if (checks.isEmpty()) return
    verifyInventoryDigests(checks, inventory.map(MediaItem::inventoryRow))
}

internal suspend fun verifyInventoryDigests(
    checks: Map<VideoIdentity, String>,
    current: List<InventoryRow>,
    readBatch: suspend (List<InventoryRow>) -> Map<VideoIdentity, VideoFingerprint> = ::fingerprintBatch,
) {
    val expected = checks.keys.associateBy { it.mediaKey }
    if (expected.size != checks.size) throw ImportContentException()
    val rows = mutableListOf<InventoryRow>()
    val seen = hashSetOf<String>()
    for (row in current) {
        val key = row.mediaKey ?: continue
        val identity = expected[key] ?: continue
        if (!seen.add(key) || row.identity() != identity) throw ImportContentException()
        rows += row
    }
    if (rows.size != checks.size) throw ImportContentException()
    try {
        for (batch in rows.chunked(FINGERPRINT_BATCH_SIZE)) {
            currentCoroutineContext().ensureActive()
            val actual = readBatch(batch)
            if (actual.size != batch.size || batch.any { row ->
                    val id = requireNotNull(row.identity())
                    checks[id] != actual[id]?.sha256
                }) {
                throw ImportContentException()
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Do not expose the local path through an IO exception or a UI error message.
        throw ImportContentException()
    }
}
