package com.example.reader.data.repository

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.media.MediaScannerConnection
import android.provider.MediaStore
import android.util.Log
import com.example.reader.data.model.MediaFolder
import com.example.reader.data.model.MediaItem
import com.example.reader.util.DimensionRecord
import com.example.reader.util.FolderCache
import com.example.reader.util.RescanDeduper
import com.example.reader.util.findStaleTimePaths
import com.example.reader.util.isFileTimeStale
import com.example.reader.util.folderComparator
import com.example.reader.util.MediaDimensionsCache
import com.example.reader.util.MediaTreeScanner
import com.example.reader.util.OsFileStat
import com.example.reader.util.SearchIndex
import com.example.reader.util.SearchableMediaEntry
import com.example.reader.util.FolderCoverStrategy
import com.example.reader.util.VideoCoverStrategy
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.example.reader.util.PreferenceKeys
import com.example.reader.util.dataStore

enum class SortMode { NAME, DATE, SIZE }
enum class SortOrder { ASC, DESC }

internal fun mediaVisibilityClause(sdk: Int): String = buildString {
    if (sdk >= Build.VERSION_CODES.Q) append(" AND ${MediaStore.Files.FileColumns.IS_PENDING} = 0")
    if (sdk >= Build.VERSION_CODES.R) append(" AND ${MediaStore.Files.FileColumns.IS_TRASHED} = 0")
}

interface MediaRepository {
    fun getAllFolders(
        sortMode: SortMode = SortMode.DATE,
        sortOrder: SortOrder = SortOrder.DESC,
        includeHidden: Boolean = false,
        folderCoverStrategy: FolderCoverStrategy = FolderCoverStrategy.LATEST,
        videoCoverStrategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S,
        coverSortMode: SortMode = SortMode.DATE,
        coverSortOrder: SortOrder = SortOrder.DESC
    ): Flow<List<MediaFolder>>

    fun getMediaByFolder(
        parentId: Long,
        sortMode: SortMode = SortMode.DATE,
        sortOrder: SortOrder = SortOrder.DESC,
        mediaType: Int? = null
    ): Flow<List<MediaItem>>

    /** Fresh system-indexed inventory for explicit classification operations; no rescans. */
    suspend fun classificationInventory(): List<MediaItem> = emptyList()

    fun searchMedia(query: String): Flow<List<MediaItem>>

    /** Emits when MediaStore content changes (new/deleted/modified files). */
    val mediaStoreChanges: kotlinx.coroutines.flow.SharedFlow<Unit>

    fun searchFolders(query: String): Flow<List<MediaFolder>>

    fun cachedFolders(): List<MediaFolder>? = null
    suspend fun persistCovers(source: List<MediaFolder>, updated: List<MediaFolder>,
                              strategy: FolderCoverStrategy, video: VideoCoverStrategy) {}

    /**
     * 检查所有文件夹里"文件时间与媒体库记录不一致"的文件，交给 MediaScanner 重扫。
     * 目的是让媒体库尽快更新，从而让**旧版的排序逻辑**自己算出新顺序。
     * @return 提交重扫的文件数
     */
    suspend fun rescanStaleFileTimes(folders: List<MediaFolder>): Int = 0
}

private val IMAGE_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "heic", "heif"
)
private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "avi", "mov", "wmv", "flv", "3gp")
private val ALL_MEDIA_EXTENSIONS = IMAGE_EXTENSIONS + VIDEO_EXTENSIONS

class AndroidMediaRepository(
    private val context: Context,
    private val contentResolver: ContentResolver,
    private val cacheDir: File? = null
) : MediaRepository {

    private val unifiedUri = MediaStore.Files.getContentUri("external")
    private val scans = FolderScans()
    override fun cachedFolders() = scans.current.folders

    override suspend fun persistCovers(source: List<MediaFolder>, updated: List<MediaFolder>,
                                       strategy: FolderCoverStrategy, video: VideoCoverStrategy) {
        withContext(Dispatchers.IO) {
            scans.exclusive { snapshot ->
                if (snapshot.folders !== source) return@exclusive
                snapshot.folders = updated
                cacheDir?.let { FolderCache.saveFolders(it, updated, strategy.name, video.name) }
            }
        }
    }

    /** 重扫去重：防止"重扫 → 通知 → 重新加载 → 再重扫"的循环。 */
    private val rescanDeduper = RescanDeduper()

    private val _mediaStoreChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    override val mediaStoreChanges: SharedFlow<Unit> = _mediaStoreChanges

    init {
        cacheDir?.let { scans.current.index.base.loadFromDisk(it) }
        val initStrategies = try {
            val prefs = runBlocking { context.dataStore.data.first() }
            Pair(
                prefs[PreferenceKeys.FOLDER_COVER_STRATEGY] ?: "LATEST",
                prefs[PreferenceKeys.VIDEO_COVER_STRATEGY] ?: "EXACT_1S"
            )
        } catch (_: Exception) { Pair("LATEST", "EXACT_1S") }
        scans.current.folders = cacheDir?.let {
            FolderCache.loadFolders(it,
                expectedFolderCoverStrategy = initStrategies.first,
                expectedVideoCoverStrategy = initStrategies.second)
        }?.takeIf { it.isNotEmpty() }?.map { folder ->
            // 重命名/移动后 coverPath 文件可能已失效，清空封面触发重新生成
            if (folder.coverPath.isNotEmpty() && !File(folder.coverPath).exists()) {
                folder.copy(coverImageUri = null, coverThumbnailPath = null)
            } else folder
        }
        registerMediaObserver()
    }

    private fun registerMediaObserver() {
        contentResolver.registerContentObserver(
            MediaStore.Files.getContentUri("external"),
            true,
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    // MediaStore mutations invalidate every derived snapshot. Searches must
                    // fall back to the resolver until the next folder scan rebuilds them.
                    scans.invalidate()
                    _mediaStoreChanges.tryEmit(Unit)
                }
            }
        )
    }

    private val fileProjection = arrayOf(
        MediaStore.Files.FileColumns._ID,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.MIME_TYPE,
        MediaStore.Files.FileColumns.SIZE,
        MediaStore.Files.FileColumns.DATE_MODIFIED,
        MediaStore.Files.FileColumns.DATE_TAKEN,
        MediaStore.Files.FileColumns.PARENT,
        MediaStore.Files.FileColumns.DATA,
        MediaStore.Files.FileColumns.MEDIA_TYPE,
        MediaStore.Files.FileColumns.ORIENTATION,
        MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
        MediaStore.MediaColumns.WIDTH,
        MediaStore.MediaColumns.HEIGHT
    )

    // ─── 文件列表 ───

    override fun getAllFolders(
        sortMode: SortMode,
        sortOrder: SortOrder,
        includeHidden: Boolean,
        folderCoverStrategy: FolderCoverStrategy,
        videoCoverStrategy: VideoCoverStrategy,
        coverSortMode: SortMode,
        coverSortOrder: SortOrder
    ): Flow<List<MediaFolder>> = flow {
        val folders = scans.exclusive { snapshot ->
            scanFolders(snapshot, sortMode, sortOrder, includeHidden, folderCoverStrategy,
                videoCoverStrategy, coverSortMode, coverSortOrder)
        }
        if (cachedFolders() === folders) emit(folders)
    }.flowOn(Dispatchers.IO)

    private suspend fun scanFolders(
        snapshot: FolderScans.Snapshot,
        sortMode: SortMode = SortMode.DATE,
        sortOrder: SortOrder = SortOrder.DESC,
        includeHidden: Boolean = false,
        folderCoverStrategy: FolderCoverStrategy = FolderCoverStrategy.LATEST,
        videoCoverStrategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S,
        coverSortMode: SortMode = SortMode.DATE,
        coverSortOrder: SortOrder = SortOrder.DESC
    ): List<MediaFolder> {
        val selection = StringBuilder(
            "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)"
        )
        val selectionArgs = mutableListOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
        )

        selection.append(mediaVisibilityClause(Build.VERSION.SDK_INT))

        if (!includeHidden) {
            val hiddenParents = getHiddenFolderParentIds(snapshot)
            if (hiddenParents.isNotEmpty()) {
                val placeholders = hiddenParents.joinToString(",") { "?" }
                selection.append(" AND ${MediaStore.Files.FileColumns.PARENT} NOT IN ($placeholders)")
                selectionArgs.addAll(hiddenParents.map { it.toString() })
            }
        }

        val sortColumn = when (sortMode) {
            SortMode.NAME -> MediaStore.Files.FileColumns.DISPLAY_NAME
            SortMode.DATE -> MediaStore.Files.FileColumns.DATE_TAKEN
            SortMode.SIZE -> MediaStore.Files.FileColumns.SIZE
        }
        val direction = if (sortOrder == SortOrder.DESC) "DESC" else "ASC"
        val fullSort = "$sortColumn $direction"

        val cursor = contentResolver.query(
            unifiedUri,
            fileProjection,
            selection.toString(),
            selectionArgs.toTypedArray(),
            fullSort
        ) ?: error("MediaStore folder query unavailable")

        val folderMap = linkedMapOf<Long, FolderAccumulator>()
        val searchBuilder = SearchIndex.Builder()
        val knownFilePaths = mutableSetOf<String>()

        cursor.use {
            val idCol = it.getColumnIndex(MediaStore.Files.FileColumns._ID)
            val nameCol = it.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val parentCol = it.getColumnIndex(MediaStore.Files.FileColumns.PARENT)
            val bucketCol = it.getColumnIndex(MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME)
            val dataCol = it.getColumnIndex(MediaStore.Files.FileColumns.DATA)
            // maxDate 用 DATE_TAKEN（拍摄时间）而非 DATE_MODIFIED，文件夹按"最近拍摄"排序更有意义
            val dateCol = it.getColumnIndex(MediaStore.Files.FileColumns.DATE_TAKEN)
            val mimeCol = it.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
            val mediaTypeCol = it.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val sizeCol = it.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
            val dateModifiedCol = it.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
            val orientCol = it.getColumnIndex(MediaStore.Files.FileColumns.ORIENTATION)
            val widthCol = it.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val heightCol = it.getColumnIndex(MediaStore.MediaColumns.HEIGHT)

            while (it.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val parent = if (parentCol >= 0) it.getLong(parentCol) else continue
                val data = if (dataCol >= 0) it.getString(dataCol) ?: "" else ""
                if (data.isNotEmpty()) knownFilePaths.add(data)
                val fileId = if (idCol >= 0) it.getLong(idCol) else continue
                val rawMime = if (mimeCol >= 0) it.getString(mimeCol) ?: "" else ""
                val mediaType = if (mediaTypeCol >= 0) it.getInt(mediaTypeCol) else 0
                val mime = normalizeMimeType(rawMime, mediaType)
                val isImage = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE || mime.startsWith("image/")
                val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO || mime.startsWith("video/")
                val size = if (sizeCol >= 0) it.getLong(sizeCol) else 0L
                val dateModified = if (dateModifiedCol >= 0) it.getLong(dateModifiedCol) else 0L
                val name = if (nameCol >= 0) it.getString(nameCol) ?: "" else ""
                val orientation = if (orientCol >= 0) it.getInt(orientCol) else 0
                val w = if (widthCol >= 0) it.getInt(widthCol) else 0
                val h = if (heightCol >= 0) it.getInt(heightCol) else 0

                val acc = folderMap.getOrPut(parent) {
                    val bucket = if (bucketCol >= 0) it.getString(bucketCol) ?: "Unknown" else "Unknown"
                    val folderPath = if (data.isNotEmpty()) data.substringBeforeLast("/") else ""
                    FolderAccumulator(
                        parent = parent,
                        folderName = bucket,
                        folderPath = folderPath,
                        coverId = fileId,
                        coverMimeType = mime,
                        coverPath = data,
                        coverDateModified = dateModified,
                        coverSize = size,
                        mediaCount = 0,
                        maxDate = 0L
                    )
                }

                acc.mediaCount++
                if (isImage) acc.hasImage = true
                if (isVideo) acc.hasVideo = true
                val dateTaken = if (dateCol >= 0) it.getLong(dateCol) else 0L
                val effectiveDate = if (dateTaken > 0) dateTaken else dateModified
                if (effectiveDate > acc.maxDate) acc.maxDate = effectiveDate

                // Track earliest/latest/random candidates for cover strategy
                if (isImage) {
                    if (effectiveDate < acc.earliestCoverDate) {
                        acc.earliestCoverDate = effectiveDate
                        acc.earliestCoverId = fileId
                        acc.earliestCoverMime = mime
                        acc.earliestCoverPath = data
                        acc.earliestCoverSize = size
                    }
                    if (effectiveDate > acc.latestCoverDate) {
                        acc.latestCoverDate = effectiveDate
                        acc.latestCoverId = fileId
                        acc.latestCoverMime = mime
                        acc.latestCoverPath = data
                        acc.latestCoverSize = size
                    }
                    acc.randomCount++
                    if (kotlin.random.Random.nextInt(acc.randomCount) == 0) {
                        acc.randomCoverId = fileId
                        acc.randomCoverMime = mime
                        acc.randomCoverPath = data
                        acc.randomCoverDate = effectiveDate
                        acc.randomCoverSize = size
                    }
                    // Track first/last by name
                    val nameLower = name.lowercase()
                    if (acc.nameFirstCoverId < 0 || nameLower < acc.nameFirstCoverName) {
                        acc.nameFirstCoverName = nameLower
                        acc.nameFirstCoverId = fileId
                        acc.nameFirstCoverMime = mime
                        acc.nameFirstCoverPath = data
                        acc.nameFirstCoverSize = size
                        acc.nameFirstCoverDateModified = dateModified
                    }
                    if (acc.nameLastCoverId < 0 || nameLower > acc.nameLastCoverName) {
                        acc.nameLastCoverName = nameLower
                        acc.nameLastCoverId = fileId
                        acc.nameLastCoverMime = mime
                        acc.nameLastCoverPath = data
                        acc.nameLastCoverSize = size
                        acc.nameLastCoverDateModified = dateModified
                    }
                    // Track first/last by size
                    if (size < acc.sizeFirstCoverSize) {
                        acc.sizeFirstCoverSize = size
                        acc.sizeFirstCoverId = fileId
                        acc.sizeFirstCoverMime = mime
                        acc.sizeFirstCoverPath = data
                        acc.sizeFirstCoverDateModified = dateModified
                    }
                    if (size > acc.sizeLastCoverSize) {
                        acc.sizeLastCoverSize = size
                        acc.sizeLastCoverId = fileId
                        acc.sizeLastCoverMime = mime
                        acc.sizeLastCoverPath = data
                        acc.sizeLastCoverDateModified = dateModified
                    }
                }

                if (acc.coverMimeType.startsWith("video/") && isImage) {
                    acc.coverId = fileId
                    acc.coverMimeType = mime
                    acc.coverPath = data
                    acc.coverDateModified = dateModified
                    acc.coverSize = size
                    acc.coverThumbnailPath = null
                }

                // Build search index (single pass, piggybacking on full MediaStore scan)
                searchBuilder.add(
                    id = fileId,
                    name = name,
                    parentId = parent,
                    mimeType = mime,
                    size = size,
                    dateModified = dateModified,
                    folderPath = data,
                    orientation = orientation,
                    width = w,
                    height = h
                )
            }
        }

        currentCoroutineContext().ensureActive()
        val index = ScanIndex(SearchIndex().apply { build(searchBuilder.build()) })
        snapshot.index = index

        // Phase 2: FileTreeWalk per folder —补漏未被 MediaStore 索引的文件
        for ((parentId, acc) in folderMap) {
            currentCoroutineContext().ensureActive()
            if (acc.folderPath.isEmpty()) continue
            val unindexed = findUnindexedFilesLight(acc.folderPath, knownFilePaths)
            if (unindexed.isEmpty()) continue
            acc.mediaCount += unindexed.size
            for (f in unindexed) {
                if (f.isVideo) acc.hasVideo = true
                if (!f.isVideo) {
                    acc.hasImage = true
                    // Track cover strategy candidates for unindexed images
                    val synthId = f.absPath.hashCode().toLong() or Long.MIN_VALUE
                    val fDate = if (f.dateModified > 0) f.dateModified else 0L
                    if (fDate < acc.earliestCoverDate) {
                        acc.earliestCoverDate = fDate
                        acc.earliestCoverId = synthId
                        acc.earliestCoverMime = f.mime
                        acc.earliestCoverPath = f.absPath
                        acc.earliestCoverSize = f.size
                    }
                    if (fDate > acc.latestCoverDate) {
                        acc.latestCoverDate = fDate
                        acc.latestCoverId = synthId
                        acc.latestCoverMime = f.mime
                        acc.latestCoverPath = f.absPath
                        acc.latestCoverSize = f.size
                    }
                    acc.randomCount++
                    if (kotlin.random.Random.nextInt(acc.randomCount) == 0) {
                        acc.randomCoverId = synthId
                        acc.randomCoverMime = f.mime
                        acc.randomCoverPath = f.absPath
                        acc.randomCoverDate = fDate
                        acc.randomCoverSize = f.size
                    }
                }
                // Update cover: prefer images over videos
                if (acc.coverMimeType.startsWith("video/") && !f.isVideo) {
                    acc.coverId = f.absPath.hashCode().toLong() or Long.MIN_VALUE // synthetic ID
                    acc.coverMimeType = f.mime
                    acc.coverPath = f.absPath
                    acc.coverDateModified = f.dateModified
                    acc.coverSize = f.size
                    acc.coverThumbnailPath = null
                }
            }
            // Add unindexed files to search index (synthetic negative IDs from path hash)
            for (f in unindexed) {
                currentCoroutineContext().ensureActive()
                index.append(SearchableMediaEntry(
                    id = f.absPath.hashCode().toLong() or Long.MIN_VALUE,
                    name = File(f.absPath).name,
                    nameLower = File(f.absPath).name.lowercase(),
                    parentId = parentId,
                    mimeTypeCode = SearchIndex.mimeCodeFromMime(f.mime),
                    size = f.size,
                    dateModified = f.dateModified,
                    folderPath = f.absPath,
                    orientation = 0,
                    width = 0,
                    height = 0
                ))
            }
        }

        // Apply cover strategy: override acc.coverId with the candidate
        // matching the user-chosen FolderCoverStrategy.
        for ((_, acc) in folderMap) {
            when (folderCoverStrategy) {
                FolderCoverStrategy.LATEST -> {
                    if (acc.latestCoverId >= 0) {
                        acc.coverId = acc.latestCoverId
                        acc.coverMimeType = acc.latestCoverMime
                        acc.coverPath = acc.latestCoverPath
                        acc.coverSize = acc.latestCoverSize
                        acc.coverThumbnailPath = null
                    }
                }
                FolderCoverStrategy.EARLIEST -> {
                    if (acc.earliestCoverId >= 0) {
                        acc.coverId = acc.earliestCoverId
                        acc.coverMimeType = acc.earliestCoverMime
                        acc.coverPath = acc.earliestCoverPath
                        acc.coverSize = acc.earliestCoverSize
                        acc.coverThumbnailPath = null
                    }
                }
                FolderCoverStrategy.RANDOM -> {
                    if (acc.randomCoverId >= 0) {
                        acc.coverId = acc.randomCoverId
                        acc.coverMimeType = acc.randomCoverMime
                        acc.coverPath = acc.randomCoverPath
                        acc.coverSize = acc.randomCoverSize
                        acc.coverThumbnailPath = null
                    }
                }
                FolderCoverStrategy.BY_SORT -> {
                    val candidate = selectCoverBySort(acc, coverSortMode, coverSortOrder)
                    if (candidate != null) {
                        acc.coverId = candidate.id
                        acc.coverMimeType = candidate.mime
                        acc.coverPath = candidate.path
                        acc.coverSize = candidate.size
                        acc.coverDateModified = candidate.dateModified
                        acc.coverThumbnailPath = null
                    }
                }
            }
        }

        val folders = folderMap.values.map { acc ->
            // Synthetic IDs (sign bit set) = unindexed files → use file:// URI
            val coverUri = if (acc.coverId < 0) {
                Uri.fromFile(File(acc.coverPath))
            } else {
                ContentUris.withAppendedId(unifiedUri, acc.coverId)
            }
            MediaFolder(
                id = acc.parent,
                folderName = acc.folderName,
                folderPath = acc.folderPath,
                coverImageUri = coverUri,
                mediaCount = acc.mediaCount,
                hasImages = acc.hasImage,
                hasVideos = acc.hasVideo,
                coverMimeType = acc.coverMimeType,
                coverPath = acc.coverPath,
                coverDateModified = acc.coverDateModified,
                coverSize = acc.coverSize,
                coverThumbnailPath = acc.coverThumbnailPath,
                sortTimeSec = acc.maxDate
            )
        }.sortedWith(folderComparator(sortMode, sortOrder))

        currentCoroutineContext().ensureActive()
        val complete = index.complete()
        if (snapshot === scans.current) {
            snapshot.index = ScanIndex(complete)
            cacheDir?.let { complete.saveToDisk(it) }
            currentCoroutineContext().ensureActive()
            if (snapshot === scans.current) {
                cacheDir?.let { FolderCache.saveFolders(it, folders, folderCoverStrategy.name, videoCoverStrategy.name) }
                snapshot.folders = folders
            }
        }
        return folders
    }

    // ─── 媒体列表（Hybrid: MediaStore → FileTreeWalk）───

    override fun getMediaByFolder(
        parentId: Long,
        sortMode: SortMode,
        sortOrder: SortOrder,
        mediaType: Int?
    ): Flow<List<MediaItem>> = flow {
        val (mediaStoreItems, folderPath) = queryMediaStoreItems(parentId, sortMode, sortOrder, mediaType)
        // 路径 → 媒体库条目：补漏遍历用它跳过已索引文件，并比对"库里时间"与"文件时间"
        val knownItems: Map<String, MediaItem> = mediaStoreItems
            .asSequence()
            .filter { it.folderPath.isNotEmpty() }
            .associateBy { it.folderPath }

        // Phase 1: 立即发射全部 MediaStore 结果（含可能过期的条目），不做任何同步 IO
        emit(mediaStoreItems)

        // 优先用 仓库缓存的 folderPath（不受 mediaType 过滤影响，且来自上次完整扫描）
        val rootPath = cachedFolders()?.find { it.id == parentId }?.folderPath?.takeIf { it.isNotEmpty() }
            ?: folderPath
        if (rootPath.isEmpty()) return@flow

        // Phase 1.5 + Phase 2 并行执行：异步过期检查 & FileTreeWalk 补漏
        val (staleItems, scan) = withContext(Dispatchers.IO) {
            val staleDeferred = async {
                mediaStoreItems.filter { item ->
                    item.folderPath.isNotEmpty() && !File(item.folderPath).exists()
                }
            }
            val scanDeferred = async {
                findUnindexedFiles(rootPath, knownItems, cacheDir, mediaType, folderParentId = parentId)
            }
            staleDeferred.await() to scanDeferred.await()
        }
        val unindexedItems = scan.items

        // 文件时间被改过（文件管理器/MT 管理器），而媒体库还没更新：
        // 只把这些文件交给 MediaScanner 重扫，媒体库更新后由 ContentObserver 触发重排。
        // 单次打开文件夹的全局预算（不是每个来源各 500）
        var scanBudget = MAX_SCAN_PER_FOLDER_OPEN
        scanBudget -= submitRescan(scan.staleTimePaths, scanBudget)

        // 已删除/改名的条目：按文件重扫，让媒体库把这些行清掉（旧的"扫目录"是无效调用）
        if (scanBudget > 0) {
            submitRescan(staleItems.map { it.folderPath }, scanBudget)
        }

        // 合并：过滤过期 + 追加未索引文件
        val stalePaths = staleItems.map { it.folderPath }.toSet()
        val validItems = if (stalePaths.isEmpty()) mediaStoreItems
            else mediaStoreItems.filter { it.folderPath !in stalePaths }
        if (staleItems.isEmpty() && unindexedItems.isEmpty()) return@flow

        val merged = (validItems + unindexedItems).sortedWith(mediaComparator(sortMode, sortOrder))
        emit(merged)
    }.flowOn(Dispatchers.IO)

    override suspend fun classificationInventory(): List<MediaItem> = withContext(Dispatchers.IO) {
        val selection = buildString {
            append("${MediaStore.Files.FileColumns.MEDIA_TYPE} = ?")
            append(mediaVisibilityClause(Build.VERSION.SDK_INT))
        }
        val cursor = contentResolver.query(unifiedUri, fileProjection, selection,
            arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()), null)
            ?: throw IllegalStateException("Video inventory is unavailable")
        val visibility = mutableMapOf<File, Boolean>()
        fun visible(dir: File): Boolean = visibility.getOrPut(dir) {
            !dir.name.startsWith('.') && !File(dir, ".nomedia").exists() &&
                (dir.parentFile?.let { visible(it) } != false)
        }
        readMediaItemsFromCursor(cursor).filter { item ->
            currentCoroutineContext().ensureActive()
            val file = File(item.folderPath)
            item.isVideo && file.isAbsolute && !file.name.startsWith('.') &&
                file.parentFile?.let { visible(it) } == true &&
                OsFileStat.stat(item.folderPath)?.let { stat ->
                    stat.isRegularFile && stat.size == item.size && stat.modifiedSec == item.dateModified
                } == true
        }
    }

    // ─── 搜索 ───

    override fun searchMedia(query: String): Flow<List<MediaItem>> = flow {
        if (query.isBlank()) {
            emit(emptyList())
            return@flow
        }

        // Fast path: pure in-memory search using pre-built index
        val snapshot = scans.current
        val index = snapshot.index
        val matchingEntries = index.search(query)
        if (matchingEntries != null) {
            if (matchingEntries.isEmpty()) {
                emit(emptyList())
                return@flow
            }
            val hiddenParents = getHiddenFolderParentIds(snapshot)
            val visibleEntries = if (hiddenParents.isEmpty()) {
                matchingEntries
            } else {
                matchingEntries.filter { it.parentId !in hiddenParents }
            }
            emit(index.base.toMediaItems(visibleEntries, unifiedUri))
            return@flow
        }

        // Fallback: index not yet built (cold start before getAllFolders completes)
        Log.d(TAG, "searchMedia: fallback SQL LIKE (index not built)")
        val selection = StringBuilder(
            "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)"
        )
        val selectionArgs = mutableListOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
        )

        selection.append(mediaVisibilityClause(Build.VERSION.SDK_INT))

        val hiddenParents = getHiddenFolderParentIds(snapshot)
        if (hiddenParents.isNotEmpty()) {
            val placeholders = hiddenParents.joinToString(",") { "?" }
            selection.append(" AND ${MediaStore.Files.FileColumns.PARENT} NOT IN ($placeholders)")
            selectionArgs.addAll(hiddenParents.map { it.toString() })
        }

        selection.append(" AND ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?")
        selectionArgs.add("%$query%")

        val cursor = contentResolver.query(
            unifiedUri, fileProjection, selection.toString(), selectionArgs.toTypedArray(),
            "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
        )
        emit(readMediaItemsFromCursor(cursor))
    }.flowOn(Dispatchers.IO)

    override fun searchFolders(query: String): Flow<List<MediaFolder>> = flow {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            emit(emptyList())
            return@flow
        }
        // Wait for a current scan rather than collecting an empty flow or starting a duplicate.
        val folders = scans.forSearch { scanFolders(it) }
        emit(folders.filter { it.folderName.contains(trimmedQuery, ignoreCase = true) })
    }.flowOn(Dispatchers.IO)

    /**
     * 提交重扫（去重 + 分片 + 单次上限），返回真正提交的文件数。
     * @param limit 单次最多提交多少（打开文件夹 500，手动刷新 2000）
     */
    private fun submitRescan(paths: Collection<String>, limit: Int): Int {
        if (paths.isEmpty()) return 0
        val claimed = rescanDeduper.claimNew(paths, limit)
        if (claimed.isEmpty()) return 0
        for (chunk in claimed.chunked(SCAN_CHUNK_SIZE)) {
            MediaScannerConnection.scanFile(context, chunk.toTypedArray(), null, null)
        }
        Log.i("MediaRepo", "提交重扫 ${claimed.size} 个文件（候选 ${paths.size}，已按 5 分钟去重）")
        return claimed.size
    }

    // ─── 内部方法 ───

    override suspend fun rescanStaleFileTimes(folders: List<MediaFolder>): Int = withContext(Dispatchers.IO) {
        val scanContext = currentCoroutineContext()
        var submitted = 0
        // 全局预算：整次手动刷新最多提交 MAX_SCAN_PER_MANUAL_REFRESH 个文件
        var budget = MAX_SCAN_PER_MANUAL_REFRESH
        for (folder in folders) {
            if (budget <= 0) break
            currentCoroutineContext().ensureActive()
            if (folder.folderPath.isEmpty()) continue

            val dbTimes = queryDateModifiedByPath(folder.id)
            if (dbTimes.isEmpty()) continue

            val files = MediaTreeScanner.scan(
                rootPath = folder.folderPath,
                mediaExtensions = ALL_MEDIA_EXTENSIONS,
                excludedDirs = EXCLUDED_DIRS,
                stat = { path -> scanContext.ensureActive(); OsFileStat.stat(path) },
                maxDepth = 1
            )
            val claimed = submitRescan(findStaleTimePaths(dbTimes, files), budget)
            submitted += claimed
            budget -= claimed
        }
        Log.i("MediaRepo", "rescanStaleFileTimes: 提交 ${submitted} 个文件")
        submitted
    }

    /** 某目录直接子文件的 路径 → 媒体库 DATE_MODIFIED。 */
    private fun queryDateModifiedByPath(folderId: Long): Map<String, Long> {
        val map = HashMap<String, Long>()
        val cursor = contentResolver.query(
            unifiedUri,
            arrayOf(MediaStore.Files.FileColumns.DATA, MediaStore.Files.FileColumns.DATE_MODIFIED),
            "${MediaStore.Files.FileColumns.PARENT} = ?",
            arrayOf(folderId.toString()),
            null
        )
        cursor?.use {
            val dataCol = it.getColumnIndex(MediaStore.Files.FileColumns.DATA)
            val modifiedCol = it.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
            if (dataCol < 0 || modifiedCol < 0) return map
            while (it.moveToNext()) {
                val data = it.getString(dataCol) ?: continue
                if (data.isEmpty()) continue
                map[data] = it.getLong(modifiedCol)
            }
        }
        return map
    }

    private fun queryMediaStoreItems(
        parentId: Long,
        sortMode: SortMode,
        sortOrder: SortOrder,
        mediaType: Int? = null
    ): Pair<List<MediaItem>, String> {
        val typeFilter = if (mediaType != null) "= ?" else "IN (?, ?)"
        val baseSelection = "${MediaStore.Files.FileColumns.PARENT} = ?" +
            " AND ${MediaStore.Files.FileColumns.MEDIA_TYPE} $typeFilter" +
            mediaVisibilityClause(Build.VERSION.SDK_INT)

        val selectionArgs = if (mediaType != null) {
            arrayOf(
                parentId.toString(),
                mediaType.toString()
            )
        } else {
            arrayOf(
                parentId.toString(),
                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
            )
        }

        val sortCol = when (sortMode) {
            SortMode.NAME -> MediaStore.Files.FileColumns.DISPLAY_NAME
            SortMode.DATE -> MediaStore.Files.FileColumns.DATE_TAKEN
            SortMode.SIZE -> MediaStore.Files.FileColumns.SIZE
        }
        val direction = if (sortOrder == SortOrder.DESC) "DESC" else "ASC"

        val cursor = contentResolver.query(
            unifiedUri, fileProjection, baseSelection, selectionArgs, "$sortCol $direction"
        )

        val items = readMediaItemsFromCursor(cursor)
        val folderPath = items.firstOrNull()?.folderPath
            ?.substringBeforeLast("/") ?: ""
        return Pair(items, folderPath)
    }

    private fun readMediaItemsFromCursor(cursor: android.database.Cursor?): List<MediaItem> {
        val items = mutableListOf<MediaItem>()
        cursor?.use {
            val idCol = it.getColumnIndex(MediaStore.Files.FileColumns._ID)
            val nameCol = it.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val mimeCol = it.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
            val sizeCol = it.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
            val dateCol = it.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
            val dataCol = it.getColumnIndex(MediaStore.Files.FileColumns.DATA)
            val parentCol = it.getColumnIndex(MediaStore.Files.FileColumns.PARENT)
            val orientCol = it.getColumnIndex(MediaStore.Files.FileColumns.ORIENTATION)
            val mediaTypeCol = it.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val widthCol = it.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val heightCol = it.getColumnIndex(MediaStore.MediaColumns.HEIGHT)

            while (it.moveToNext()) {
                val id = if (idCol >= 0) it.getLong(idCol) else continue
                val name = if (nameCol >= 0) it.getString(nameCol) ?: "" else ""
                val mime = if (mimeCol >= 0) it.getString(mimeCol) ?: "" else ""
                val size = if (sizeCol >= 0) it.getLong(sizeCol) else 0L
                val date = if (dateCol >= 0) it.getLong(dateCol) else 0L
                val data = if (dataCol >= 0) it.getString(dataCol) ?: "" else ""
                val parent = if (parentCol >= 0) it.getLong(parentCol) else 0L
                val orientation = if (orientCol >= 0) it.getInt(orientCol) else 0
                val mediaType = if (mediaTypeCol >= 0) it.getInt(mediaTypeCol) else 0
                val w = if (widthCol >= 0) it.getInt(widthCol) else 0
                val h = if (heightCol >= 0) it.getInt(heightCol) else 0

                // 不做同步 exists() 检查，由 getMediaByFolder 异步过期检查处理
                items.add(
                    MediaItem(
                        uri = ContentUris.withAppendedId(unifiedUri, id),
                        name = name,
                        mimeType = mime,
                        size = size,
                        dateModified = date,
                        folderPath = data,
                        parentId = parent,
                        orientation = orientation,
                        mediaType = mediaType,
                        width = w,
                        height = h
                    )
                )
            }
        }
        return items
    }

    /** BitmapFactory.inJustDecodeBounds 解码图片尺寸，不加载像素数据 */
    private fun decodeBounds(uriStr: String): DimensionRecord? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (uriStr.startsWith("content://")) {
                contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                }
            } else {
                BitmapFactory.decodeFile(uriStr.removePrefix("file://"), opts)
            }
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                DimensionRecord(opts.outWidth, opts.outHeight)
            } else null
        } catch (_: Exception) { null }
    }

    /** 单次 stat 扫描得到的轻量信息 — 不构造 Uri，不解码尺寸。 */
    private data class UnindexedFileInfo(
        val absPath: String,
        val mime: String,
        val isVideo: Boolean,
        val dateModified: Long,
        val size: Long
    )

    /**
     * Root-level scan for folder-level aggregation (count + cover).
     * Only scans files directly in the folder (no subdirectories) for performance.
     * Subdirectory files are discovered when user opens the folder (getMediaByFolder Phase 2).
     * Skips files already known to MediaStore ([knownFilePaths]).
     */
    private suspend fun findUnindexedFilesLight(
        rootPath: String,
        knownFilePaths: Set<String>
    ): List<UnindexedFileInfo> {
        val items = mutableListOf<UnindexedFileInfo>()
        try {
            val scanContext = currentCoroutineContext()
            // 只扫直接子文件：maxDepth = 1（ADR-007 D6：单次 Os.stat，类型/大小/mtime 一次拿到）
            val files = MediaTreeScanner.scan(
                rootPath = rootPath,
                mediaExtensions = ALL_MEDIA_EXTENSIONS,
                excludedDirs = EXCLUDED_DIRS,
                stat = { path -> scanContext.ensureActive(); OsFileStat.stat(path) },
                maxDepth = 1
            )
            for (info in files) {
                if (info.path in knownFilePaths) continue
                items.add(
                    UnindexedFileInfo(
                        absPath = info.path,
                        mime = estimateMimeType(info.extension),
                        isVideo = info.extension in VIDEO_EXTENSIONS,
                        dateModified = info.modifiedSec,
                        size = info.size
                    )
                )
            }
        } catch (_: SecurityException) { }
        return items
    }

    /** 打开文件夹时一次遍历的结果：补漏条目 + 需要重扫的文件。 */
    private data class FolderScanResult(
        val items: List<MediaItem>,
        /** 文件实际 mtime 与媒体库记录不一致的路径（需要交给 MediaScanner 重扫） */
        val staleTimePaths: List<String>
    )

    private suspend fun findUnindexedFiles(
        rootPath: String,
        knownItems: Map<String, MediaItem>,
        cacheDir: File?,
        mediaType: Int? = null,
        preloadedCache: MutableMap<String, DimensionRecord>? = null,
        folderParentId: Long = 0L
    ): FolderScanResult {
        val cache = preloadedCache ?: if (cacheDir != null) MediaDimensionsCache.load(cacheDir) else null
        val recordsToSave = if (cacheDir != null) mutableMapOf<String, DimensionRecord>() else null
        val items = mutableListOf<MediaItem>()
        val staleTimePaths = mutableListOf<String>()

        try {
            // ADR-007 D6：单次 Os.stat 遍历（类型/大小/mtime 一次拿到），替代 walkTopDown 的多重 stat
            val files = MediaTreeScanner.scan(
                rootPath = rootPath,
                mediaExtensions = ALL_MEDIA_EXTENSIONS,
                excludedDirs = EXCLUDED_DIRS,
                stat = OsFileStat::stat
            )
            for (info in files) {
                currentCoroutineContext().ensureActive()

                val known = knownItems[info.path]
                if (known != null) {
                    // 已索引：只在"文件时间被改过、媒体库还没更新"时登记，稍后交给 MediaScanner
                    if (isFileTimeStale(known.dateModified, info.modifiedSec)) {
                        staleTimePaths.add(info.path)
                    }
                    continue
                }

                val isVideo2 = info.extension in VIDEO_EXTENSIONS
                val mime = estimateMimeType(info.extension)
                val (w, h) = if (!isVideo2) {
                    val uriStr = Uri.fromFile(File(info.path)).toString()
                    val cached = cache?.get(uriStr)
                    if (cached != null) {
                        Pair(cached.width, cached.height)
                    } else {
                        val decoded = decodeBounds(info.path)
                        if (decoded != null) {
                            recordsToSave?.put(uriStr, decoded)
                            Pair(decoded.width, decoded.height)
                        } else Pair(0, 0)
                    }
                } else Pair(0, 0)

                items.add(
                    MediaItem(
                        uri = Uri.fromFile(File(info.path)),
                        name = info.name,
                        mimeType = mime,
                        size = info.size,
                        dateModified = info.modifiedSec,
                        folderPath = info.path,
                        parentId = folderParentId,
                        orientation = 0,
                        mediaType = if (isVideo2) MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                            else MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE,
                        width = w,
                        height = h
                    )
                )
            }
        } catch (_: SecurityException) { }

        if (recordsToSave != null && recordsToSave.isNotEmpty() && cache != null) {
            cache.putAll(recordsToSave)
            MediaDimensionsCache.save(cacheDir!!, cache)
        }

        val filteredItems = if (mediaType != null) {
            items.filter { it.mediaType == mediaType }
        } else items
        return FolderScanResult(
            items = filteredItems,
            staleTimePaths = staleTimePaths
        )
    }

    private fun normalizeMimeType(mime: String, mediaType: Int): String {
        if (mime.isNotEmpty()) return mime
        return when (mediaType) {
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> "image/*"
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> "video/*"
            else -> ""
        }
    }

    private fun estimateMimeType(ext: String): String = when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "heic", "heif" -> "image/heic"
        "avif" -> "image/avif"
        "tiff", "tif" -> "image/tiff"
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        else -> "application/octet-stream"
    }

    private fun mediaComparator(sortMode: SortMode, sortOrder: SortOrder): Comparator<MediaItem> {
        val cmp: Comparator<MediaItem> = when (sortMode) {
            SortMode.NAME -> compareBy { it.name.lowercase() }
            SortMode.DATE -> compareByDescending { it.dateModified }
            SortMode.SIZE -> compareByDescending { it.size }
        }
        return if (sortOrder == SortOrder.ASC) cmp.reversed() else cmp
    }

    // --- .nomedia 检测 ---

    // A disk-only list of parent IDs cannot detect .nomedia changes while the app was closed.
    private suspend fun getHiddenFolderParentIds(snapshot: FolderScans.Snapshot): Set<Long> =
        snapshot.hiddenLock.withLock {
            snapshot.hidden ?: mutableSetOf<Long>().also { parents ->
                for (root in getStorageRoots()) findNomediaFolders(root, parents)
                snapshot.hidden = parents
            }
        }

    private suspend fun findNomediaFolders(dir: File, result: MutableSet<Long>, depth: Int = 0) {
        currentCoroutineContext().ensureActive()
        if (depth > 12) return
        val files = dir.listFiles() ?: return
        var hasNomedia = false

        for (file in files) {
            if (file.name == ".nomedia" && file.isFile) {
                hasNomedia = true
                break
            }
        }

        if (hasNomedia) {
            val parentId = resolveParentId(dir.absolutePath)
            if (parentId >= 0) {
                result.add(parentId)
                return
            }
        }

        for (file in files) {
            if (file.isDirectory && !file.name.startsWith(".") &&
                file.name != "Android" && file.name != "cache"
            ) {
                findNomediaFolders(file, result, depth + 1)
            }
        }
    }

    private fun resolveParentId(path: String): Long {
        val cursor = contentResolver.query(
            MediaStore.Files.getContentUri("external"),
            arrayOf(MediaStore.Files.FileColumns.PARENT),
            "${MediaStore.Files.FileColumns.DATA} LIKE ?",
            arrayOf("$path/%"),
            null
        )
        return cursor?.use {
            if (it.moveToFirst()) {
                val col = it.getColumnIndex(MediaStore.Files.FileColumns.PARENT)
                if (col >= 0) it.getLong(col) else -1L
            } else -1L
        } ?: -1L
    }

    private fun getStorageRoots(): List<File> {
        val roots = mutableListOf<File>()
        roots.add(File("/storage/emulated/0"))

        val storageDir = File("/storage")
        if (storageDir.isDirectory) {
            storageDir.listFiles()?.forEach { file ->
                if (file.isDirectory && file.name != "emulated" && file.name != "self") {
                    roots.add(file)
                }
            }
        }

        return roots
    }

    private class FolderAccumulator(
        val parent: Long,
        val folderName: String,
        val folderPath: String,
        var coverId: Long,
        var coverMimeType: String,
        var coverPath: String,
        var coverDateModified: Long,
        var coverSize: Long,
        var coverThumbnailPath: String? = null,
        var mediaCount: Int,
        var maxDate: Long,
        var hasImage: Boolean = false,
        var hasVideo: Boolean = false,
        // Cover strategy candidates
        var earliestCoverId: Long = -1L,
        var earliestCoverDate: Long = Long.MAX_VALUE,
        var earliestCoverMime: String = "",
        var earliestCoverPath: String = "",
        var earliestCoverSize: Long = 0L,
        var latestCoverId: Long = -1L,
        var latestCoverDate: Long = Long.MIN_VALUE,
        var latestCoverMime: String = "",
        var latestCoverPath: String = "",
        var latestCoverSize: Long = 0L,
        var randomCoverId: Long = -1L,
        var randomCoverMime: String = "",
        var randomCoverPath: String = "",
        var randomCoverDate: Long = 0L,
        var randomCoverSize: Long = 0L,
        var randomCount: Int = 0,
        // First/last by file name (for BY_SORT NAME mode)
        var nameFirstCoverId: Long = -1L,
        var nameFirstCoverMime: String = "",
        var nameFirstCoverPath: String = "",
        var nameFirstCoverSize: Long = 0L,
        var nameFirstCoverDateModified: Long = 0L,
        var nameFirstCoverName: String = "",
        var nameLastCoverId: Long = -1L,
        var nameLastCoverMime: String = "",
        var nameLastCoverPath: String = "",
        var nameLastCoverSize: Long = 0L,
        var nameLastCoverDateModified: Long = 0L,
        var nameLastCoverName: String = "",
        // First/last by file size (for BY_SORT SIZE mode)
        var sizeFirstCoverId: Long = -1L,
        var sizeFirstCoverMime: String = "",
        var sizeFirstCoverPath: String = "",
        var sizeFirstCoverSize: Long = Long.MAX_VALUE,
        var sizeFirstCoverDateModified: Long = 0L,
        var sizeLastCoverId: Long = -1L,
        var sizeLastCoverMime: String = "",
        var sizeLastCoverPath: String = "",
        var sizeLastCoverSize: Long = 0L,
        var sizeLastCoverDateModified: Long = 0L
    )
    private data class CoverCandidate(
        val id: Long, val mime: String, val path: String,
        val size: Long, val dateModified: Long
    )

    private fun selectCoverBySort(
        acc: FolderAccumulator,
        sortMode: SortMode,
        sortOrder: SortOrder
    ): CoverCandidate? {
        return when (sortMode) {
            SortMode.DATE -> {
                if (sortOrder == SortOrder.DESC) {
                    if (acc.latestCoverId >= 0) CoverCandidate(
                        acc.latestCoverId, acc.latestCoverMime,
                        acc.latestCoverPath, acc.latestCoverSize, 0L
                    ) else null
                } else {
                    if (acc.earliestCoverId >= 0) CoverCandidate(
                        acc.earliestCoverId, acc.earliestCoverMime,
                        acc.earliestCoverPath, acc.earliestCoverSize, 0L
                    ) else null
                }
            }
            SortMode.NAME -> {
                if (sortOrder == SortOrder.ASC) {
                    if (acc.nameFirstCoverId >= 0) CoverCandidate(
                        acc.nameFirstCoverId, acc.nameFirstCoverMime,
                        acc.nameFirstCoverPath, acc.nameFirstCoverSize,
                        acc.nameFirstCoverDateModified
                    ) else null
                } else {
                    if (acc.nameLastCoverId >= 0) CoverCandidate(
                        acc.nameLastCoverId, acc.nameLastCoverMime,
                        acc.nameLastCoverPath, acc.nameLastCoverSize,
                        acc.nameLastCoverDateModified
                    ) else null
                }
            }
            SortMode.SIZE -> {
                if (sortOrder == SortOrder.ASC) {
                    if (acc.sizeFirstCoverId >= 0) CoverCandidate(
                        acc.sizeFirstCoverId, acc.sizeFirstCoverMime,
                        acc.sizeFirstCoverPath, acc.sizeFirstCoverSize,
                        acc.sizeFirstCoverDateModified
                    ) else null
                } else {
                    if (acc.sizeLastCoverId >= 0) CoverCandidate(
                        acc.sizeLastCoverId, acc.sizeLastCoverMime,
                        acc.sizeLastCoverPath, acc.sizeLastCoverSize,
                        acc.sizeLastCoverDateModified
                    ) else null
                }
            }
        }
    }

    companion object {
        private const val TAG = "MediaRepo"
        private val EXCLUDED_DIRS = setOf("Android", "cache", "tmp", "temp", "data")

        /** MediaScanner 单次提交的分片大小（避免 Binder 事务过大）。 */
        private const val SCAN_CHUNK_SIZE = 200

        /** 打开一个文件夹时，单次最多提交多少文件重扫。 */
        private const val MAX_SCAN_PER_FOLDER_OPEN = 500

        /** 手动刷新时，单次最多提交多少文件重扫。 */
        private const val MAX_SCAN_PER_MANUAL_REFRESH = 2_000
    }
}
