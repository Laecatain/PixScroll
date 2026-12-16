package com.example.reader.data.classification

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val digestPattern = Regex("[0-9a-f]{64}")
internal data class VideoFingerprint(val sha256: String, val quickSha256: String) {
    init { require(digestPattern.matches(sha256) && digestPattern.matches(quickSha256)) }
}
private const val BLOCK = 65536
internal const val FINGERPRINT_BATCH_SIZE = 50

internal fun fingerprintBatches(rows: List<InventoryRow>): List<List<InventoryRow>> = rows
    .filter { it.identity() != null }
    .sortedWith(compareBy({ it.stamp.path }, { it.mediaKey }))
    .chunked(FINGERPRINT_BATCH_SIZE)

/** Hash the full stream and the three candidate windows in one bounded-memory pass. */
internal suspend fun fingerprint(input: InputStream, size: Long): VideoFingerprint {
    require(size > 0)
    val full = MessageDigest.getInstance("SHA-256")
    val quick = MessageDigest.getInstance("SHA-256")
    val offsets = if (size <= 3L * BLOCK) longArrayOf() else longArrayOf(0, (size - BLOCK) / 2, size - BLOCK)
    val buffer = ByteArray(BLOCK)
    var position = 0L
    while (position < size) {
        currentCoroutineContext().ensureActive()
        val count = input.read(buffer, 0, minOf(size - position, BLOCK.toLong()).toInt())
        if (count <= 0) throw IOException("Short video read")
        full.update(buffer, 0, count)
        for (offset in offsets) {
            val start = maxOf(position, offset)
            val end = minOf(position + count, offset + BLOCK)
            if (start < end) quick.update(buffer, (start - position).toInt(), (end - start).toInt())
        }
        position += count
    }
    if (input.read() != -1) throw IOException("Video grew while hashing")
    currentCoroutineContext().ensureActive()
    val digest = full.digest().hex()
    return VideoFingerprint(digest, if (offsets.isEmpty()) digest else quick.digest().hex())
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

/** Only used on a fresh local inventory, never on paths supplied by a report. */
internal suspend fun fingerprintBatch(rows: List<InventoryRow>): Map<VideoIdentity, VideoFingerprint> {
    require(rows.size in 1..FINGERPRINT_BATCH_SIZE)
    val result = mutableMapOf<VideoIdentity, VideoFingerprint>()
    for (row in rows) {
        currentCoroutineContext().ensureActive()
        val identity = requireNotNull(row.identity())
        val file = File(row.stamp.path)
        val modified = file.lastModified()
        fun verify() {
            if (!file.isFile || file.length() != row.stamp.size || modified / 1000 != row.stamp.dateModified ||
                modified != file.lastModified()) throw IOException("Video changed while hashing")
        }
        verify()
        val hashes = file.inputStream().use { fingerprint(it, row.stamp.size) }
        verify()
        result[identity] = hashes
    }
    return result
}
