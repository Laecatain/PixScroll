package com.example.reader.ui.folderlist

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.reader.ReaderApp
import com.example.reader.data.model.MediaFolder
import com.example.reader.data.repository.MediaRepository
import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder
import com.example.reader.util.ThumbnailManager
import com.example.reader.util.saveFolderSortMode
import com.example.reader.util.saveFolderSortOrder
import com.example.reader.util.settingsFlow
import com.example.reader.util.FolderCoverStrategy
import com.example.reader.util.VideoCoverStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val TAG = "FolderListVM"

class FolderListViewModel(
    private val repository: MediaRepository,
    private val application: Application? = null
) : ViewModel() {

    var sortMode by mutableStateOf(SortMode.DATE)
        private set
    var sortOrder by mutableStateOf(SortOrder.DESC)
        private set
    var folderCoverStrategy by mutableStateOf(FolderCoverStrategy.LATEST)
        private set
    var videoCoverStrategy by mutableStateOf(VideoCoverStrategy.EXACT_1S)
        private set
    var coverSortMode by mutableStateOf(SortMode.DATE)
        private set
    var coverSortOrder by mutableStateOf(SortOrder.DESC)
        private set

    private var coverJob: Job? = null

    private val _state: MutableStateFlow<FolderUiState>
    val state: StateFlow<FolderUiState>

    private val thumbnailManager = application?.let { ThumbnailManager(it) }
    private var loadJob: Job? = null
    private var rescanJob: Job? = null

    /** 手动刷新进行中（顶部按钮显示进度）。 */
    var isRescanning by mutableStateOf(false)
        private set


    val imageFolders: StateFlow<List<MediaFolder>>
    val videoFolders: StateFlow<List<MediaFolder>>

    init {
        val cached = repository.cachedFolders()
        _state = MutableStateFlow(if (cached.isNullOrEmpty()) FolderUiState.Loading else FolderUiState.Success(cached))
        state = _state.asStateFlow()

        imageFolders = _state.map { s ->
            if (s is FolderUiState.Success) s.folders.filter { it.hasImages } else emptyList()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        videoFolders = _state.map { s ->
            if (s is FolderUiState.Success) s.folders.filter { it.hasVideos } else emptyList()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        if (application != null) {
            // One collector handles the initial preferences and subsequent changes without a gap.
            viewModelScope.launch {
                var initial = true
                application.settingsFlow().collect { settings ->
                    val newMode = try {
                        SortMode.valueOf(settings.folderSortMode)
                    } catch (_: IllegalArgumentException) { SortMode.DATE }
                    val newOrder = try {
                        SortOrder.valueOf(settings.folderSortOrder)
                    } catch (_: IllegalArgumentException) { SortOrder.DESC }
                    val newCoverStrategy = try {
                        FolderCoverStrategy.valueOf(settings.folderCoverStrategy)
                    } catch (_: IllegalArgumentException) { FolderCoverStrategy.LATEST }
                    val newVideoStrategy = try {
                        VideoCoverStrategy.valueOf(settings.videoCoverStrategy)
                    } catch (_: IllegalArgumentException) { VideoCoverStrategy.EXACT_1S }
                    val newCoverSortMode = try {
                        SortMode.valueOf(settings.coverSortMode)
                    } catch (_: IllegalArgumentException) { SortMode.DATE }
                    val newCoverSortOrder = try {
                        SortOrder.valueOf(settings.coverSortOrder)
                    } catch (_: IllegalArgumentException) { SortOrder.DESC }
                    if (initial || newMode != sortMode || newOrder != sortOrder ||
                        newCoverStrategy != folderCoverStrategy || newVideoStrategy != videoCoverStrategy ||
                        newCoverSortMode != coverSortMode || newCoverSortOrder != coverSortOrder) {
                        if (!initial && newVideoStrategy != videoCoverStrategy) {
                            thumbnailManager?.clearCache()
                        }
                        initial = false
                        sortMode = newMode
                        sortOrder = newOrder
                        folderCoverStrategy = newCoverStrategy
                        videoCoverStrategy = newVideoStrategy
                        coverSortMode = newCoverSortMode
                        coverSortOrder = newCoverSortOrder
                        loadFolders()
                    }
                }
            }
            // 响应 MediaStore 变化（新拍照、删除文件等），debounce 1s 合并连续信号
            viewModelScope.launch {
                repository.mediaStoreChanges
                    .debounce(1000)
                    .collect {
                        Log.d(TAG, "MediaStore changed, auto-refreshing folders")
                        loadFolders()
                    }
            }
        } else {
            // 无 Application（测试）: 默认排序首次加载
            loadFolders()
        }
    }

    fun updateSortMode(mode: SortMode) {
        sortMode = mode
        application?.let { app ->
            viewModelScope.launch { app.saveFolderSortMode(mode.name) }
        }
        loadFolders()
    }

    fun updateSortOrder(order: SortOrder) {
        sortOrder = order
        application?.let { app ->
            viewModelScope.launch { app.saveFolderSortOrder(order.name) }
        }
        loadFolders()
    }

    fun toggleSortOrder() {
        val newOrder = if (sortOrder == SortOrder.DESC) SortOrder.ASC else SortOrder.DESC
        sortOrder = newOrder
        application?.let { app ->
            viewModelScope.launch { app.saveFolderSortOrder(newOrder.name) }
        }
        loadFolders()
    }

    /** 重试加载（错误恢复） */
    fun retry() {
        loadFolders()
    }

    /**
     * 手动刷新：找出「文件时间与媒体库不一致」的文件并交给 MediaScanner 重扫。
     *
     * 媒体库更新后，仓库的 ContentObserver 会触发 [loadFolders]，用**旧版的排序逻辑**重新排；
     * 这里不需要自己算顺序。
     */
    fun refreshFileTimes() {
        if (rescanJob?.isActive == true) return
        val folders = (_state.value as? FolderUiState.Success)?.folders ?: return
        if (folders.isEmpty()) return

        isRescanning = true
        rescanJob = viewModelScope.launch {
            try {
                val started = System.currentTimeMillis()
                val submitted = repository.rescanStaleFileTimes(folders)
                Log.d(TAG, "刷新: 提交 $submitted 个文件重扫, cost=${System.currentTimeMillis() - started}ms")
                if (submitted > 0) {
                    // 媒体库扫描是异步的：给系统一点时间，再兜底拉一次（通知可能被合并或丢失）
                    delay(1_500)
                    loadFolders()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "刷新失败: ${e.message}")
            } finally {
                isRescanning = false
            }
        }
    }

    private fun loadFolders() {
        loadJob?.cancel()
        coverJob?.cancel()
        if (_state.value !is FolderUiState.Success) {
            _state.value = FolderUiState.Loading
        }
        loadJob = viewModelScope.launch {
            try {
                repository.getAllFolders(sortMode = sortMode, sortOrder = sortOrder, folderCoverStrategy = folderCoverStrategy, videoCoverStrategy = videoCoverStrategy, coverSortMode = coverSortMode, coverSortOrder = coverSortOrder)
                    .onStart { Log.d(TAG, "Flow.onStart [thread=${Thread.currentThread().name}]") }
                    .onEach { folders ->
                        Log.d(TAG, "Flow.onEach: ${folders.size} 个文件夹 [thread=${Thread.currentThread().name}]")
                        _state.value = FolderUiState.Success(folders)
                        refreshCoverThumbnailCache(folders)
                    }
                    .onCompletion { cause ->
                        Log.d(TAG, "Flow.onCompletion [thread=${Thread.currentThread().name}] cause=$cause")
                    }
                    .collect { /* onEach 已处理 */ }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Flow 异常: ${e.message}", e)
                _state.value = FolderUiState.Error(e.message ?: "加载失败")
            }
        }
    }

    private fun refreshCoverThumbnailCache(folders: List<MediaFolder>) {
        val manager = thumbnailManager ?: return
        coverJob?.cancel()
        val source = _state.value as? FolderUiState.Success ?: return
        val strategy = folderCoverStrategy
        val video = videoCoverStrategy
        coverJob = viewModelScope.launch {
            try {
                var changed = false
                val updated = folders.map { folder ->
                    if (!folder.coverIsVideo || folder.coverPath.isEmpty() || folder.coverThumbnailPath != null) {
                        return@map folder
                    }
                    val file = manager.generateThumbnail(folder.coverPath, folder.coverDateModified,
                        folder.coverSize, video) ?: return@map folder
                    changed = true
                    folder.copy(coverThumbnailPath = file.absolutePath)
                }
                // A folder ID alone cannot distinguish covers after re-sorting or replacing a file.
                if (changed && _state.value === source && strategy == folderCoverStrategy && video == videoCoverStrategy) {
                    _state.value = FolderUiState.Success(updated)
                    repository.persistCovers(folders, updated, strategy, video)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "缩略图缓存刷新失败: ${e.message}", e)
            }
        }
    }

    class Factory(private val application: Application) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return FolderListViewModel(
                (application as ReaderApp).mediaRepository,
                application
            ) as T
        }
    }
}
