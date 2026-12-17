package com.example.reader.ui.common

import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision
import com.example.reader.data.model.MediaItem
import com.example.reader.util.ThumbnailManager
import com.example.reader.util.VideoCoverStrategy
import com.example.reader.util.gridThumbnailTarget
import com.example.reader.util.isUsableThumbnail
import com.example.reader.util.videoFrameParameters

private val PLACEHOLDER_DRAWABLE = ColorDrawable(0xFF2C2C2E.toInt())

/**
 * 网格/列表缩略图专用 AsyncImage 封装。
 * .size(300) 避免解码全分辨率。
 *
 * 用于 [MediaFolder.coverImageUri] 等简单 Uri 场景。
 */
@Composable
fun AsyncGridImage(
    uri: Uri?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop
) {
    val context = LocalContext.current
    val request = remember(uri) {
        ImageRequest.Builder(context)
            .data(uri)
            .size(300)
            .crossfade(100)
            .placeholder(PLACEHOLDER_DRAWABLE)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        modifier = modifier,
        contentScale = contentScale
    )
}

/**
 * 网格/列表缩略图（支持视频缓存）。
 * - 按当前视频版本和策略定位 L2 文件，不直接信任旧的 thumbnailPath。
 * - 若文件丢失、为空或 Coil 解码失败，回退原视频一次。
 * - 磁盘未命中时回退到 Coil VideoFrameDecoder 实时抽帧，成功后自动回写 L2 缓存
 * - 所有请求统一应用 crossfade(100) + 深色占位符消除 UI pop-in
 */
@Composable
fun AsyncGridImage(
    item: MediaItem,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    thumbnailManager: ThumbnailManager? = null,
    videoCoverStrategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S
) {
    val context = LocalContext.current
    val cachedFile = remember(item, thumbnailManager, videoCoverStrategy) {
        thumbnailManager?.gridThumbnailTarget(item, videoCoverStrategy)
    }
    val failed = remember(cachedFile) { mutableStateOf(false) }
    val model = remember(item, thumbnailManager, videoCoverStrategy, failed.value) {
        val request = ImageRequest.Builder(context)
            .size(300)
            .crossfade(100)
            .placeholder(PLACEHOLDER_DRAWABLE)
        if (cachedFile != null && !failed.value && cachedFile.isUsableThumbnail()) {
            request.data(cachedFile)
                .precision(Precision.EXACT)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .listener(onError = { _, _ -> failed.value = true })
        } else {
            request.data(item.uri)
            if (item.isVideo) request.parameters(item.videoFrameParameters(videoCoverStrategy))
            if (cachedFile != null && thumbnailManager != null) {
                request.listener(onSuccess = { _, result ->
                    val drawable = result.drawable
                    if (drawable is BitmapDrawable && !cachedFile.isUsableThumbnail()) {
                        val bitmap = drawable.bitmap
                        if (maxOf(bitmap.width, bitmap.height) <= 300) {
                            thumbnailManager.saveBitmap(bitmap, cachedFile)
                        } else {
                            thumbnailManager.save(bitmap, cachedFile)
                        }
                    }
                })
            }
        }
        request.build()
    }

    AsyncImage(
        model = model,
        contentDescription = contentDescription,
        modifier = modifier,
        contentScale = contentScale
    )
}
