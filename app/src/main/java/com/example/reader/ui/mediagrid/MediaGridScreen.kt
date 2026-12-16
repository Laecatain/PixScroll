package com.example.reader.ui.mediagrid

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.example.reader.data.model.MediaItem
import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder
import com.example.reader.ui.common.AsyncGridImage
import com.example.reader.ui.common.FastScroller
import com.example.reader.ui.reader.ReaderViewModel
import com.example.reader.util.PlayerPreloader
import com.example.reader.util.PreferenceKeys
import com.example.reader.util.VideoCoverStrategy
import com.example.reader.util.ThumbnailManager
import com.example.reader.util.sortOrderLabel
import com.example.reader.util.dataStore
import com.example.reader.util.rememberVideoPlayerPreference
import com.example.reader.util.shouldOpenInApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaGridScreen(
    parentId: Long,
    mediaType: Int? = null,
    onImageClick: (index: Int, targetUri: String?) -> Unit,
    onVideoClick: (path: String, thumbnailPath: String?) -> Unit,
    onBack: () -> Unit,
    viewModel: ReaderViewModel = viewModel(
        factory = ReaderViewModel.Factory(
            LocalContext.current.applicationContext as Application,
            parentId,
            mediaType = mediaType
        )
    )
) {
    val state by viewModel.state.collectAsState()
    var showSortMenu by remember { mutableStateOf(false) }
    var onlyCurrentFolder by remember { mutableStateOf(false) }
    LaunchedEffect(viewModel.hasVideoFolderSortOverride) {
        onlyCurrentFolder = mediaType == 3 && viewModel.hasVideoFolderSortOverride
    }
    val gridState = rememberLazyGridState()

    val context = LocalContext.current
    val thumbnailManager = remember { ThumbnailManager(context) }

    // ── 导航守卫：防止双击快速导航；返回时自动复位 ──
    var isNavigating by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
            isNavigating = false
            viewModel.resumeWork()
        }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // ── 清理预热：离开 Grid 时释放未取走的预热播放器 ──
    DisposableEffect(Unit) {
        onDispose { PlayerPreloader.release() }
    }

    val gridColumns = remember {
        try {
            runBlocking {
                val prefs = context.dataStore.data.first()
                prefs[PreferenceKeys.GRID_COLUMNS] ?: 3
            }
        } catch (_: Exception) { 3 }
    }

    // Video player preference — gated use in onClick below to skip prewarm when SYSTEM
    val videoPlayerPreference by rememberVideoPlayerPreference()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.folderName.ifEmpty { "媒体列表" }) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { showSortMenu = true }) {
                            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "排序")
                        }
                        DropdownMenu(
                            expanded = showSortMenu,
                            onDismissRequest = { showSortMenu = false }
                        ) {
                            val sortModes = listOf(
                                SortMode.DATE to "按日期",
                                SortMode.NAME to "按名称",
                                SortMode.SIZE to "按大小"
                            )
                            sortModes.forEach { (mode, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        viewModel.setSortMode(mode, onlyCurrentFolder = onlyCurrentFolder)
                                        showSortMenu = false
                                    },
                                    leadingIcon = if (mode == state.sortMode) {
                                        { Icon(Icons.Filled.Check, contentDescription = null) }
                                    } else null
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(sortOrderLabel(state.sortMode, state.sortOrder)) },
                                onClick = {
                                    if (onlyCurrentFolder) {
                                        viewModel.setSortOrder(
                                            if (state.sortOrder == SortOrder.DESC) SortOrder.ASC else SortOrder.DESC,
                                            onlyCurrentFolder = true
                                        )
                                    } else {
                                        viewModel.toggleSortOrder()
                                    }
                                    showSortMenu = false
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("仅当前文件夹") },
                                onClick = {
                                    onlyCurrentFolder = !onlyCurrentFolder
                                    if (onlyCurrentFolder) {
                                        viewModel.enableCurrentVideoFolderSortOverride()
                                    } else {
                                        viewModel.clearCurrentVideoFolderSortOverride()
                                    }
                                },
                                leadingIcon = {
                                    Icon(
                                        if (onlyCurrentFolder) Icons.Filled.RadioButtonChecked
                                        else Icons.Filled.RadioButtonUnchecked,
                                        contentDescription = if (onlyCurrentFolder) "已启用，仅当前文件夹" else "未启用，仅当前文件夹"
                                    )
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        when {
            state.isLoading -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
            state.error != null -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    Text(state.error ?: "加载失败")
                }
            }
            state.mediaItems.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    Text("该文件夹中没有图片或视频")
                }
            }
            else -> {
                Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(gridColumns),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        itemsIndexed(state.mediaItems, key = { _, item -> item.uri ?: item.name }) { index, item ->
                            MediaGridCell(
                                item = item,
                                thumbnailManager = thumbnailManager,
                                videoCoverStrategy = viewModel.videoCoverStrategy,
                                onClick = {
                                    if (item.isVideo) {
                                        if (isNavigating) return@MediaGridCell
                                        isNavigating = true
                                        // Only the in-app path needs ExoPlayer prewarm + thumbnail backfill cancel
                                        if (shouldOpenInApp(videoPlayerPreference)) {
                                            viewModel.stopAllWork()
                                            item.uri?.let { uri ->
                                                val uriStr = uri.toString()
                                                PlayerPreloader.prewarm(context, uriStr, item.width, item.height)
                                                onVideoClick(uriStr, item.thumbnailPath)
                                            }
                                        } else {
                                            item.uri?.let { uri ->
                                                onVideoClick(uri.toString(), item.thumbnailPath)
                                            }
                                        }
                                    } else {
                                        onImageClick(index, item.uri?.toString())
                                    }
                                }
                            )
                        }
                    }
                    FastScroller(
                        gridState = gridState,
                        itemCount = state.mediaItems.size,
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }
            }
        }
    }
}

@Composable
private fun MediaGridCell(
    item: MediaItem,
    thumbnailManager: ThumbnailManager?,
    videoCoverStrategy: VideoCoverStrategy = VideoCoverStrategy.EXACT_1S,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        AsyncGridImage(
            item = item,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
            thumbnailManager = thumbnailManager,
            videoCoverStrategy = videoCoverStrategy
        )
        if (item.isVideo) {
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.5f),
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("▶", color = Color.White)
                }
            }
        }
    }
}
