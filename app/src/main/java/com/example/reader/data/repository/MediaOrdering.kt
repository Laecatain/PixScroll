package com.example.reader.data.repository

import com.example.reader.data.model.MediaItem
import com.example.reader.util.FolderCoverStrategy
import kotlin.random.Random

/** MediaStore's DATE_TAKEN is milliseconds; DATE_MODIFIED and stat mtime are seconds. */
internal fun mediaDateSec(takenMillis: Long, modifiedSec: Long): Long =
    if (takenMillis > 0L) takenMillis / 1000L else modifiedSec

/** The grid's historical NAME preference uses DESC for A→Z; cover settings are independent. */
internal fun mediaComparator(mode: SortMode, order: SortOrder): Comparator<MediaItem> {
    val base: Comparator<MediaItem> = when (mode) {
        SortMode.NAME -> compareBy<MediaItem, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
            .thenBy { it.folderPath }
        SortMode.DATE -> compareByDescending { it.dateModified }
        SortMode.SIZE -> compareByDescending { it.size }
    }
    return if (order == SortOrder.ASC) base.reversed() else base
}

internal data class CoverCandidate(
    val id: Long,
    val mime: String,
    val path: String,
    val name: String,
    val size: Long,
    val dateModified: Long,
    val sortTimeSec: Long = dateModified,
)

/** Keep only the current winner. Negative synthetic IDs are valid candidates, not sentinels. */
internal class FolderCoverPicker(
    private val strategy: FolderCoverStrategy,
    private val mode: SortMode,
    private val order: SortOrder,
    private val random: Random = Random.Default,
) {
    private var image: CoverCandidate? = null
    private var imageCount = 0

    fun consider(candidate: CoverCandidate) {
        val current = image
        imageCount++
        val replace = when {
            current == null -> true
            strategy == FolderCoverStrategy.RANDOM -> random.nextInt(imageCount) == 0
            strategy == FolderCoverStrategy.LATEST -> candidate.sortTimeSec > current.sortTimeSec
            strategy == FolderCoverStrategy.EARLIEST -> candidate.sortTimeSec < current.sortTimeSec
            else -> {
                val comparison = when (mode) {
                    SortMode.NAME -> candidate.name.compareTo(current.name, ignoreCase = true)
                    SortMode.DATE -> candidate.sortTimeSec.compareTo(current.sortTimeSec)
                    SortMode.SIZE -> candidate.size.compareTo(current.size)
                }
                if (order == SortOrder.ASC) comparison < 0 else comparison > 0
            }
        }
        if (replace) image = candidate
    }

    fun selectedOr(firstMedia: CoverCandidate): CoverCandidate = image ?: firstMedia
}
