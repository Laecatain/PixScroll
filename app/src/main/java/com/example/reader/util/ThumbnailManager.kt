package com.example.reader.util

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import coil.request.Parameters
import com.example.reader.data.model.MediaItem

/** Coil adds parameter values to its URI-based memory key, including the source revision. */
internal fun MediaItem.videoFrameParameters(strategy: VideoCoverStrategy): Parameters =
    Parameters.Builder()
        .set("video_cover_strategy", strategy.name)
        .set("video_revision", "$dateModified:$size")
        .build()

/** A previously backfilled path can refer to a different strategy or an evicted file. */
internal fun ThumbnailManager.gridThumbnailTarget(item: MediaItem, strategy: VideoCoverStrategy): File? =
    if (item.isVideo && item.folderPath.isNotBlank()) {
        getThumbFile(item.folderPath, item.dateModified, item.size, strategy)
    } else null

internal fun File.isUsableThumbnail(): Boolean = isFile && length() > 0L

/**
 * 视频缩略图管理器：L1 内存缓存 + L2 磁盘缓存。
 *
 * ── L1 内存缓存 ──
 *   LruCache<String, Bitmap>，键为 MD5，值为 RGB_565 Bitmap。
 *   默认 4MB（~120 张 300px 缩略图），LRU 淘汰时自动 recycle()。
 *   写入路径（save / saveBitmap / generateThumbnailSync）均同时填充 L1 + L2。
 *
 * ── L2 磁盘缓存 ──
 *   cacheDir/thumbnails/{md5}.jpg，300px JPEG，quality=80。
 *   键基于 (path + lastModified + size) 的 MD5，文件内容变化自动失效。
 *
 * ── 读取优先级 ──
 *   getBitmap(): L1 内存 → L2 磁盘解码 → null
 *   Coil 加载: 直读 L2 磁盘文件（无需视频解码），Coil 自身 memory cache 兜底
 *
 * 抽帧引擎：
 * - API 27+: MediaMetadataRetriever.getScaledFrameAtTime — native 层缩放
 * - API 26:  getFrameAtTime + 手动 scaleToMaxDimension（回退）
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ThumbnailManager internal constructor(private val thumbDir: File) {

    constructor(context: Context) : this(
        File(context.cacheDir, "thumbnails").apply { mkdirs() }
    )

    companion object {
        private const val THUMB_QUALITY = 80
        private const val THUMB_MAX_DIMENSION = 300
        /** L1 内存缓存上限：4MB（~120 张 300px RGB_565 缩略图 ~32KB/张） */
        private const val MEMORY_CACHE_MAX_BYTES = 4 * 1024 * 1024
        private val thumbDispatcher = Dispatchers.IO.limitedParallelism(2)
    }

    // ══════════════════════════════════════════════════
    //  L1 内存缓存
    // ══════════════════════════════════════════════════

    /**
     * L1 内存缓存。
     * - 键 = MD5（与 L2 磁盘文件名一致，不含扩展名）
     * - 值 = RGB_565 Bitmap（显存占用减半）
     * - 淘汰回调中自动 recycle()，防止 native 内存泄漏
     */
    private val memoryCache = object : LruCache<String, Bitmap>(MEMORY_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int = bitmap.allocationByteCount
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            // Do not recycle here: LruCache callbacks race with get()+copy() and callers
            // may still be reading the value. Bitmap native memory is reclaimed by GC.
        }
    }

    // ══════════════════════════════════════════════════
    //  公共 API
    // ══════════════════════════════════════════════════

    /**
     * 从 L1 内存 → L2 磁盘依次查找，返回缓存的 Bitmap（可能为 null）。
     * L2 命中时自动解码并升温 L1，下次访问走内存。
     */
    fun getBitmap(
        path: String, lastModified: Long, size: Long,
        strategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S
    ): Bitmap? {
        val key = cacheKey(path, lastModified, size, strategy)
        // 1. L1 内存命中：返回独立副本，避免调用方持有的 Bitmap 被 LRU 淘汰回调 recycle。
        memoryCache.get(key)?.let { cached ->
            return cached.copy(Bitmap.Config.RGB_565, false)
        }
        // 2. L2 磁盘命中 → 解码并升温 L1
        val file = File(thumbDir, "$key.jpg")
        if (file.exists()) {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            if (bitmap != null) {
                val cached = bitmap.copy(Bitmap.Config.RGB_565, false)
                if (cached != null) {
                    memoryCache.put(key, cached)
                    bitmap.recycle() // 仅在副本创建成功后释放原始 Bitmap
                    return cached.copy(Bitmap.Config.RGB_565, false)
                }
                return bitmap
            }
            return null
        }
        return null
    }

    /** 返回缓存文件对象（可能不存在），基于 path + lastModified + size 生成键。 */
    fun getThumbFile(
        path: String, lastModified: Long, size: Long,
        strategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S
    ): File {
        val key = cacheKey(path, lastModified, size, strategy)
        return File(thumbDir, "$key.jpg")
    }

    /** 检查该视频的缩略图是否已缓存（L1 内存或 L2 磁盘）。 */
    fun exists(
        path: String, lastModified: Long, size: Long,
        strategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S
    ): Boolean {
        val key = cacheKey(path, lastModified, size, strategy)
        return memoryCache.get(key) != null || File(thumbDir, "$key.jpg").exists()
    }

    /**
     * 从已有的 Bitmap 保存为缩略图缓存文件。
     * 同步执行（供 Coil onSuccess 回调使用，运行在 Coil 后台线程）。
     * 自动写入 L2 磁盘 + L1 内存缓存。
     */
    fun save(bitmap: Bitmap, file: File): File? {
        return ThumbnailFiles.save(file) {
            try {
                val scaled = scaleToMaxDimension(bitmap, THUMB_MAX_DIMENSION)
                try {
                    writeBitmap(scaled, file)
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * Save a bitmap that is already at or below the target max dimension.
     * Skips the scale check when bitmap is already small enough.
     * 自动写入 L2 磁盘 + L1 内存缓存。
     */
    fun saveBitmap(bitmap: Bitmap, file: File): File? {
        return ThumbnailFiles.save(file) { writeBitmap(bitmap, file) }
    }

    private fun writeBitmap(bitmap: Bitmap, file: File): File? {
        return try {
            val published = ThumbnailFiles.publish(file) { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, out)
            }
            if (!published) return null
            val cached = bitmap.copy(Bitmap.Config.RGB_565, false)
            if (cached != null) memoryCache.put(file.nameWithoutExtension, cached)
            file
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 生成视频缩略图并写入 L2 磁盘 + L1 内存缓存。
     * 所有 IO（包括 exists 检查）均在 thumbDispatcher 上执行。
     */
    suspend fun generateThumbnail(
        videoPath: String,
        dateModified: Long,
        size: Long,
        strategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S
    ): File? {
        return withContext(thumbDispatcher) {
            val file = getThumbFile(videoPath, dateModified, size, strategy)
            ThumbnailFiles.generate(file) {
                // L1 may outlive its disk file after cache eviction.
                memoryCache.get(file.nameWithoutExtension)?.let { writeBitmap(it, file) }
                    ?: generateThumbnailSync(videoPath, file, strategy)
            }
        }
    }

    /** 清除所有缓存缩略图（L1 内存 + L2 磁盘）。 */
    fun clearCache() {
        thumbDir.listFiles()?.forEach { it.delete() }
        memoryCache.evictAll()
    }

    /**
     * 响应系统内存紧张 —— 由 Application.onTrimMemory() 调用。
     *
     * @param level ComponentCallbacks2.TRIM_MEMORY_* 级别
     */
    fun trimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> memoryCache.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> memoryCache.trimToSize(MEMORY_CACHE_MAX_BYTES / 2)
        }
    }

    // ── 内部方法 ──

    /**
     * 用 MediaMetadataRetriever 抽取视频帧，写入 L2 磁盘 + L1 内存缓存。
     *
     * API 27+ 走 getScaledFrameAtTime（native 层缩放，避免分配全尺寸 Bitmap）；
     * API 26  走 getFrameAtTime + 手动缩放。
     */
    private fun generateThumbnailSync(
        videoPath: String,
        file: File,
        strategy: VideoCoverStrategy
    ): File? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoPath)
            val bitmap = extractFrameScaled(retriever, strategy) ?: return null
            try {
                writeBitmap(bitmap, file)
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    /**
     * 在 API 27+ 上用 getScaledFrameAtTime 以 native 层缩放抽取帧，
     * 避免分配全分辨率 Bitmap。自动维持原始宽高比。
     *
     * API 26 回退到 getFrameAtTime（全分辨率）+ 手动缩放。
     */
    private fun extractFrameScaled(
        retriever: MediaMetadataRetriever,
        strategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S
    ): Bitmap? {
        val durationMs = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_DURATION
        )?.toLongOrNull() ?: 0L

        val timeUs = when (strategy) {
            VideoCoverStrategy.EXACT_1S -> 1_000_000L
            VideoCoverStrategy.MID_FRAME -> {
                val safeDuration = durationMs.coerceAtLeast(1000)
                val midMs = (safeDuration * 4 / 10).coerceIn(500, safeDuration - 200)
                midMs * 1000
            }
            VideoCoverStrategy.CLOSEST_KEYFRAME -> {
                val safeDuration = durationMs.coerceAtLeast(1000)
                val targetMs = (safeDuration * 3 / 10).coerceIn(500, safeDuration - 200)
                targetMs * 1000
            }
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            // 查询原始尺寸以计算等比例目标尺寸
            val origWidth = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val origHeight = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            val (targetW, targetH) = computeTargetSize(origWidth, origHeight, THUMB_MAX_DIMENSION)

            retriever.getScaledFrameAtTime(
                timeUs,                                          // 根据 strategy 计算的抽帧时间
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,       // 最近关键帧
                targetW, targetH
            )
        } else {
            val full = retriever.getFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            )
            full?.let { scaleToMaxDimension(it, THUMB_MAX_DIMENSION) }
        }
    }


    /** 计算保持宽高比的缩放目标尺寸，最长边不超过 maxDimension。 */
    private fun computeTargetSize(origW: Int, origH: Int, maxDimension: Int): Pair<Int, Int> {
        if (origW <= 0 || origH <= 0) return Pair(maxDimension, maxDimension)
        val longestEdge = maxOf(origW, origH)
        if (longestEdge <= maxDimension) return Pair(origW, origH)
        val ratio = maxDimension.toFloat() / longestEdge
        return Pair(
            (origW * ratio).toInt().coerceAtLeast(1),
            (origH * ratio).toInt().coerceAtLeast(1)
        )
    }

    private fun cacheKey(
        path: String, lastModified: Long, size: Long,
        strategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S
    ): String = hashKey("$path$lastModified$size${strategy.name}")

    private fun hashKey(input: String): String {
        val digest = MessageDigest.getInstance("MD5")
        return digest.digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    /** 按最长边缩放，保持宽高比。确保 L2 缓存文件 ~20-50KB。 */
    private fun scaleToMaxDimension(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val longestEdge = maxOf(bitmap.width, bitmap.height)
        if (longestEdge <= maxDimension) return bitmap
        val ratio = maxDimension.toFloat() / longestEdge
        val newWidth = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val newHeight = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
    }
}
