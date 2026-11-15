package com.example.reader.data.model

import android.net.Uri
import androidx.compose.runtime.Immutable

@Immutable
data class MediaFolder(
    val id: Long,
    val folderName: String,
    val folderPath: String,
    val coverImageUri: Uri?,
    val mediaCount: Int,
    val hasImages: Boolean = true,
    val hasVideos: Boolean = true,
    val coverMimeType: String = "",
    val coverPath: String = "",
    val coverDateModified: Long = 0L,
    val coverSize: Long = 0L,
    val coverThumbnailPath: String? = null,
    /** 媒体库口径的时间（无文件时间索引时的回退值），见 FolderSorting.effectiveSortTime() */
    val sortTimeSec: Long = 0L
) {
    val coverIsVideo: Boolean get() = coverMimeType.startsWith("video/")
}
