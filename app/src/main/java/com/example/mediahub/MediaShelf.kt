package com.example.mediahub

import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class MediaKind(
    val title: String,
    val placeholder: String,
    val startLabel: String,
    val emptyTitle: String,
    val emptyButton: String
) {
    VIDEO("电影", "视频", "开始播放", "选择一个包含多个视频文件的电影文件夹", "选择电影文件夹"),
    ANIME("动漫", "视频", "开始播放", "选择一个包含多个动漫视频文件的文件夹", "选择动漫文件夹"),
    TV("电视剧", "视频", "开始播放", "选择一个包含多个电视剧视频文件的文件夹", "选择电视剧文件夹"),
    NOVEL("小说", "TXT", "开始阅读", "选择一个包含多个 TXT 小说的文件夹", "选择小说文件夹"),
    MUSIC("音乐", "音频", "开始播放", "选择一个包含多个音频文件的文件夹", "选择音乐文件夹"),
    AUDIOBOOK("有声书", "音频", "开始播放", "选择一个包含多个音频文件的有声书文件夹", "选择有声书文件夹"),
    ASMR("ASMR", "音频", "开始播放", "选择一个包含多个音频文件的 ASMR 文件夹", "选择 ASMR 文件夹");

    /** 视频类（电影、动漫与电视剧）共用封面、竖版双高卡片与播放详情样式。 */
    val isVideo: Boolean
        get() = this == VIDEO || this == ANIME || this == TV
}

// 视频/动漫时长缓存，滚动列表时避免同一文件反复探测。
internal val mediaDurationCache = java.util.concurrent.ConcurrentHashMap<String, Long>()

/** 视频/动漫/小说/音乐/有声书/ASMR 共用的书架页：卡片、标签栏、搜索，样式与漫画书架一致。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MediaShelfScreen(
    kind: MediaKind,
    items: List<MediaItem>,
    loading: Boolean,
    message: String?,
    folderUri: Uri?,
    tagsFor: (MediaItem) -> List<String>,
    onMenu: () -> Unit,
    onPickFolder: () -> Unit,
    onRescan: () -> Unit,
    onOpen: (MediaItem) -> Unit,
    viewsFor: ((MediaItem) -> Int)? = null,
    authorFor: ((MediaItem) -> String)? = null,
    searchRequest: String? = null,
    onSearchRequestConsumed: () -> Unit = {},
    topContent: (@Composable () -> Unit)? = null,
    woodStyle: Boolean = false
) {
    var selectedTags by remember { mutableStateOf<Set<String>>(emptySet()) }
    var searchOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }

    // 详情页点作者：直接回到书架并填入作者名搜索，同时清掉标签筛选。
    LaunchedEffect(searchRequest) {
        val request = searchRequest?.trim().orEmpty()
        if (request.isNotEmpty()) {
            selectedTags = emptySet()
            query = request
            searchOpen = true
            onSearchRequestConsumed()
        }
    }

    val allTags = items.flatMap(tagsFor).distinct().sorted()
    LaunchedEffect(allTags) {
        selectedTags = selectedTags.intersect(allTags.toSet())
    }

    val needle = query.trim()
    val visibleItems = items.filter { item ->
        val itemTags = tagsFor(item)
        val itemAuthor = authorFor?.invoke(item).orEmpty()
        val tagMatches = selectedTags.isEmpty() || selectedTags.all { it in itemTags }
        val textMatches = needle.isEmpty() ||
            item.name.contains(needle, ignoreCase = true) ||
            itemTags.any { it.contains(needle, ignoreCase = true) } ||
            itemAuthor.contains(needle, ignoreCase = true)
        tagMatches && textMatches
    }

    // 浏览量从高到低：默认就按这个顺序排，浏览量相同保持原顺序。
    val orderedItems = if (viewsFor != null) {
        visibleItems.sortedByDescending { viewsFor(it) }
    } else {
        visibleItems
    }
    val shelfContext = LocalContext.current

    DisposableEffect(woodStyle) {
        if (woodStyle) {
            val activityWindow = (shelfContext as? android.app.Activity)?.window
            val controller = activityWindow?.let {
                androidx.core.view.WindowCompat.getInsetsController(it, it.decorView)
            }
            controller?.isAppearanceLightStatusBars = false
            controller?.isAppearanceLightNavigationBars = false
            activityWindow?.navigationBarColor = android.graphics.Color.rgb(0x2F, 0x6B, 0xD8)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                activityWindow?.isNavigationBarContrastEnforced = false
            }
            onDispose {
                activityWindow?.navigationBarColor = android.graphics.Color.TRANSPARENT
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    activityWindow?.isNavigationBarContrastEnforced = true
                }
                controller?.isAppearanceLightStatusBars = true
                controller?.isAppearanceLightNavigationBars = true
            }
        } else {
            onDispose { }
        }
    }

    val videoGroups = if (kind.isVideo) remember(orderedItems) { groupMedia(orderedItems) } else emptyList()
    val resetFilters: () -> Unit = {
        selectedTags = emptySet()
        query = ""
        searchOpen = false
    }

    if (woodStyle) {
        NovelWoodShelf(
            kind = kind,
            items = orderedItems,
            videoGroups = videoGroups,
            headerCount = if (kind.isVideo) videoGroups.size else orderedItems.size,
            allTags = allTags,
            selectedTags = selectedTags,
            onClearTags = { selectedTags = emptySet() },
            onToggleTag = { tag ->
                selectedTags = if (tag in selectedTags) selectedTags - tag else selectedTags + tag
            },
            onReset = resetFilters,
            query = query,
            onQueryChange = { query = it },
            searchOpen = searchOpen,
            onToggleSearch = {
                searchOpen = !searchOpen
                if (!searchOpen) query = ""
            },
            loading = loading,
            message = message,
            folderUri = folderUri,
            onMenu = onMenu,
            onPickFolder = onPickFolder,
            onRescan = onRescan,
            onOpen = onOpen
        )
        return
    }

    // 音乐等非木质书架没有折叠头部：原生网格向下滚动时回调，未输入关键字时自动收起搜索框。
    val downTick = remember { mutableIntStateOf(0) }
    val textController = remember { TextMediaShelfController(shelfContext) }
    DisposableEffect(Unit) {
        onDispose { textController.detach() }
    }
    LaunchedEffect(searchOpen, query) {
        snapshotFlow { downTick.intValue }.collect { tick ->
            if (tick > 0 && searchOpen && query.isBlank()) {
                searchOpen = false
                query = ""
            }
        }
    }

    Scaffold(
        containerColor = if (woodStyle) ShelfWood else MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = if (woodStyle) {
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = ShelfBarBlue,
                        titleContentColor = Color.White,
                        navigationIconContentColor = Color.White,
                        actionIconContentColor = Color.White
                    )
                } else {
                    TopAppBarDefaults.topAppBarColors()
                },
                title = { Text("${kind.title}（${visibleItems.size}）", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onMenu) {
                        Icon(Icons.Default.Menu, contentDescription = "主菜单")
                    }
                },
                actions = {

                    // 搜索图标放在"重新扫描"左边：按名称或标签筛选。
                    IconButton(onClick = {
                        searchOpen = !searchOpen
                        if (!searchOpen) query = ""
                    }) {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = "搜索名称或标签",
                            tint = when {
                                woodStyle -> Color.White
                                searchOpen || query.isNotEmpty() -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    TextButton(
                        onClick = onRescan,
                        colors = if (woodStyle) {
                            ButtonDefaults.textButtonColors(contentColor = Color.White)
                        } else {
                            ButtonDefaults.textButtonColors()
                        }
                    ) { Text("重新扫描") }
                }
            )
        }
    ) { padding ->
        if (folderUri == null) {
            MediaEmptyHint(
                title = kind.emptyTitle,
                buttonText = kind.emptyButton,
                onPick = onPickFolder,
                modifier = Modifier.padding(padding)
            )
        } else {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .then(
                        if (woodStyle) {
                            Modifier.background(ShelfWood)
                        } else {
                            Modifier.padding(horizontal = 16.dp)
                        }
                    )
            ) {
                topContent?.invoke()
                if (items.isNotEmpty()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .then(
                                if (woodStyle) {
                                    Modifier
                                        .background(Color.White)
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                } else {
                                    Modifier
                                }
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = selectedTags.isEmpty(),
                                onClick = { selectedTags = emptySet() },
                                label = { Text(ALL_TAGS) }, shape = RectangleShape
                            )
                            allTags.forEach { tag ->
                                val selected = tag in selectedTags
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        selectedTags = if (selected) selectedTags - tag else selectedTags + tag
                                    },
                                    label = { Text(tag) }, shape = RectangleShape
                                )
                            }
                            AssistChip(
                                onClick = resetFilters,
                                label = { Text("重置") },
                                shape = RectangleShape
                            )
                        }
                        }
                    if (searchOpen) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("搜索${kind.title}、作者或标签") },
                            trailingIcon = {
                                if (query.isNotEmpty()) {
                                    TextButton(onClick = { query = "" }) { Text("清除") }
                                }
                            }
                        )
                    }
                    if (!woodStyle) {
                        Spacer(Modifier.height(8.dp))
                    }
                }

                if (loading) {
                    Column(Modifier.fillMaxWidth()) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            "正在扫描${kind.title}…",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .background(Color.White.copy(alpha = 0.88f))
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                }
                message?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }

                val emptyText = when {
                    loading -> null
                    items.isEmpty() -> null
                    visibleItems.isEmpty() -> "没有匹配的${kind.title}。"
                    else -> null
                }
                if (emptyText != null) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text(emptyText, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                        val portrait = maxWidth < maxHeight
                        val columns = if (portrait) 4 else 6
                        val dens = LocalDensity.current
                        val gapPx = with(dens) { 16.dp.roundToPx() }
                        val sidePadPx = with(dens) { 16.dp.roundToPx() }
                        val widthPx = constraints.maxWidth
                        // 与 TextMediaShelfController 的布局保持一致：每格左右各分一半列间距，
                        // 格子宽度 = (可用宽度 / 列数) - 列间距。
                        val cellWidthPx = (((widthPx - sidePadPx * 2).coerceAtLeast(1)) / columns - gapPx)
                            .coerceAtLeast(1)
                        val coverHpx = (cellWidthPx / 0.72f).roundToInt().coerceAtLeast(1)
                        val titleGapPx = with(dens) { 6.dp.roundToPx() }
                        val titleAreaPx = with(dens) { 20.sp.roundToPx() }
                        val spec = remember(columns, widthPx, titleGapPx, titleAreaPx) {
                            TextCardSpec(cellWidthPx, coverHpx, titleGapPx, titleAreaPx)
                        }
                        val coverBg = MaterialTheme.colorScheme.surfaceVariant.toArgb()
                        val coverFg = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
                        val titleFg = MaterialTheme.colorScheme.onSurface.toArgb()
                        AndroidView(
                            factory = { ctx ->
                                RecyclerView(ctx).also { rv -> textController.attach(rv) }
                            },
                            update = { _ ->
                                textController.update(
                                    items = orderedItems,
                                    spec = spec,
                                    newColumns = columns,
                                    coverBg = coverBg,
                                    coverFg = coverFg,
                                    titleFg = titleFg,
                                    onOpen = { item -> onOpen(item) },
                                    onScrollDown = { downTick.intValue = downTick.intValue + 1 }
                                )
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }
}

/** 分页书架：固定列数、每页固定行数，左右滑动翻页。 */
@Composable
internal fun <T> PagedShelfGrid(
    items: List<T>,
    columns: Int,
    rowsPerPage: Int,
    modifier: Modifier = Modifier,
    initialPage: Int = 0,
    onPageChange: ((Int) -> Unit)? = null,
    card: @Composable (T, DpSize) -> Unit
) {
    val pageSize = columns * rowsPerPage
    // 页码由外部保存：从详情/阅读器返回时书架子树会重建，页码不能丢。
    val pages = remember(items) {
        items.chunked(pageSize).ifEmpty { listOf(emptyList()) }
    }
    val pagerState = rememberPagerState(
        initialPage = initialPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
    ) { pages.size }

    LaunchedEffect(pagerState.currentPage) {
        onPageChange?.invoke(pagerState.currentPage)
    }

    Column(modifier) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            pageSpacing = 16.dp
        ) { pageIndex ->
            val pageItems = pages[pageIndex]
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val hGap = 16.dp
                val vGap = 20.dp
                val cellWidth = (maxWidth - hGap * (columns - 1)) / columns
                val cellHeight = (maxHeight - vGap * (rowsPerPage - 1)) / rowsPerPage
                // 卡片下方要放名字，封面可用高度比单元格略小。
                val maxCover = DpSize(
                    width = cellWidth,
                    height = (cellHeight - 34.dp).coerceAtLeast(80.dp)
                )
                Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(vGap)
                ) {
                    for (row in 0 until rowsPerPage) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(hGap)
                        ) {
                            for (col in 0 until columns) {
                                val item = pageItems.getOrNull(row * columns + col)
                                Box(
                                    Modifier.weight(1f),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (item != null) card(item, maxCover)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (pages.size > 1) {
            Text(
                "第 ${pagerState.currentPage + 1} / ${pages.size} 页",
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun MediaCard(kind: MediaKind, item: MediaItem, maxCover: DpSize, onOpen: () -> Unit) {
    val context = LocalContext.current
    val cover = remember(item.key, kind) {
        if (kind.isVideo) videoCoverFile(context, item) else null
    }
    var coverReady by remember(item.key, kind) { mutableStateOf(cover?.isFile == true) }
    var coverAspect by remember(item.key, kind) { mutableStateOf<Float?>(null) }
    var durationMs by remember(item.key, kind) { mutableStateOf(mediaDurationCache[item.key]) }

    LaunchedEffect(item.key, kind) {
        if (kind.isVideo) {
            withContext(Dispatchers.IO) {
                if (!coverReady) {
                    runCatching { ensureVideoCover(context, item) }
                    coverReady = cover?.isFile == true
                }
                if (cover != null && cover.isFile) {
                    coverAspect = runCatching { bitmapAspect(cover) }.getOrNull()
                }
            }
            val duration = mediaDurationCache[item.key]
                ?: runCatching { probeMediaDuration(context, item) }.getOrNull()
                    ?.also { if (it > 0) mediaDurationCache[item.key] = it }
            durationMs = duration
        }
    }

    // 视频封面用真实画面比例：横屏视频就是横向卡片，不会出现上下空白。
    val cardAspect = if (kind.isVideo) (coverAspect ?: 16f / 10f) else 0.72f
    val coverWidth = minOf(maxCover.width, maxCover.height * cardAspect)
    val coverHeight = coverWidth / cardAspect

    Column(
        Modifier.fillMaxWidth().clickable(onClick = onOpen),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .width(coverWidth)
                .height(coverHeight)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            if (kind.isVideo && coverReady && cover != null && cover.isFile) {
                AsyncImage(
                    model = ImageRequest.Builder(context).data(cover)
                        .memoryCacheKey("${cover.absolutePath}:${cover.lastModified()}")
                        .build(),
                    contentDescription = item.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit
                )
            } else if (kind.isVideo) {
                Text(
                    kind.placeholder,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    item.name,
                    modifier = Modifier.padding(horizontal = 10.dp),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (kind.isVideo) {
                durationMs?.takeIf { it > 0 }?.let { duration ->
                    Surface(
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                        color = Color.Black.copy(alpha = 0.68f),
                        shape = RectangleShape
                    ) {
                        Text(
                            formatDurationLabel(duration),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 13.sp,
                            color = Color.White
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            item.name,
            // 视频名通常很长，卡片上给两行，横屏也能看清。
            maxLines = if (kind.isVideo) 2 else 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
    }
}

/** 视频/小说/音乐详情页：布局与漫画详情页一致，可管理标签后进入播放/阅读。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun MediaDetailScreen(
    kind: MediaKind,
    item: MediaItem,
    tags: List<String>,
    views: Int? = null,
    chapterText: String? = null,
    author: String = "",
    onEditAuthor: (String) -> Unit = {},
    onOpenAuthor: (String) -> Unit = {},
    onBack: () -> Unit,
    onStart: () -> Unit,
    onAddTag: (String) -> Unit,
    onRemoveTag: (String) -> Unit,
    onMenu: () -> Unit = {}
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    // 复制后给个反馈：系统选择菜单的"复制"没有回调，改为监听剪贴板变化。
    DisposableEffect(Unit) {
        val manager = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        val listener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
        }
        manager.addPrimaryClipChangedListener(listener)
        onDispose { manager.removePrimaryClipChangedListener(listener) }
    }
    val cover = remember(item.key, kind) {
        if (kind.isVideo) videoCoverFile(context, item) else null
    }
    var coverReady by remember(item.key, kind) { mutableStateOf(cover?.isFile == true) }
    var coverAspect by remember(item.key, kind) { mutableStateOf<Float?>(null) }
    var durationMs by remember(item.key, kind) { mutableStateOf<Long?>(null) }
    var tagEditorOpen by remember { mutableStateOf(false) }
    var authorEditorOpen by remember { mutableStateOf(false) }

    BackHandler { onBack() }

    DisposableEffect(kind) {
        if (kind == MediaKind.NOVEL || kind.isVideo) {
            val activityWindow = (context as? android.app.Activity)?.window
            val controller = activityWindow?.let {
                androidx.core.view.WindowCompat.getInsetsController(it, it.decorView)
            }
            controller?.isAppearanceLightStatusBars = false
            controller?.isAppearanceLightNavigationBars = false
            activityWindow?.navigationBarColor = android.graphics.Color.rgb(0x2F, 0x6B, 0xD8)
            activityWindow?.navigationBarDividerColor = android.graphics.Color.rgb(0x2F, 0x6B, 0xD8)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                activityWindow?.isNavigationBarContrastEnforced = false
            }
            onDispose {
                activityWindow?.navigationBarColor = android.graphics.Color.TRANSPARENT
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    activityWindow?.isNavigationBarContrastEnforced = true
                }
                controller?.isAppearanceLightStatusBars = true
                controller?.isAppearanceLightNavigationBars = true
            }
        } else {
            onDispose { }
        }
    }

    LaunchedEffect(item.key, kind) {
        if (kind != MediaKind.NOVEL && durationMs == null) {
            durationMs = withContext(Dispatchers.IO) { probeMediaDuration(context, item) }
        }
        if (kind.isVideo) {
            if (!coverReady) {
                withContext(Dispatchers.IO) { runCatching { ensureVideoCover(context, item) } }
                coverReady = cover?.isFile == true
            }
            if (cover != null && cover.isFile) {
                coverAspect = withContext(Dispatchers.IO) {
                    runCatching { bitmapAspect(cover) }.getOrNull()
                }
            }
        }
    }

    if (tagEditorOpen) {
        TagEditorDialog(
            comicName = item.name,
            tags = tags,
            onAdd = onAddTag,
            onRemove = onRemoveTag,
            onDismiss = { tagEditorOpen = false }
        )
    }

    if (authorEditorOpen) {
        var authorInput by remember { mutableStateOf(author) }
        AlertDialog(
            onDismissRequest = { authorEditorOpen = false },
            title = { Text("作者") },
            text = {
                OutlinedTextField(
                    value = authorInput,
                    onValueChange = { authorInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("作者名称") }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onEditAuthor(authorInput.trim())
                    authorEditorOpen = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { authorEditorOpen = false }) { Text("取消") }
            }
        )
    }

    val detailWood = painterResource(R.drawable.shelf_wood)
    val woodDetailStyle = kind == MediaKind.NOVEL || kind.isVideo
    Scaffold(
        containerColor = if (woodDetailStyle) ShelfWood else MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = if (woodDetailStyle) {
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = ShelfBarBlue,
                        titleContentColor = Color.White,
                        navigationIconContentColor = Color.White
                    )
                } else {
                    TopAppBarDefaults.topAppBarColors()
                },
                title = { Text("${kind.title}详情", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onMenu) {
                        Icon(Icons.Default.Menu, contentDescription = "主菜单")
                    }
                }
            )
        }
    ) { padding ->
        // 点空白处取消文字选中：改这个 key 会重建 SelectionContainer，选中状态随之清掉。
        var clearSelectionKey by remember { mutableIntStateOf(0) }
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .then(
                    if (woodDetailStyle) {
                        Modifier.drawBehind { with(detailWood) { draw(size) } }
                    } else {
                        Modifier
                    }
                )
                .padding(20.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var consumed = false
                        var moved = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: break
                            if (change.isConsumed) consumed = true
                            if ((change.position - down.position).getDistance() > 24f) moved = true
                            if (!change.pressed) {
                                if (!consumed && !moved) clearSelectionKey++
                                break
                            }
                        }
                    }
                }
        ) {
            val wide = maxWidth >= 600.dp
            val detailAspect = if (kind.isVideo) (coverAspect ?: 16f / 10f) else 0.72f
            val coverBase = if (kind.isVideo) 560.dp else 420.dp
            // 按可用高度计算封面尺寸，保证封面完整显示、详情页不需要上下滑动
            val coverWidth = minOf(
                if (wide) coverBase else 260.dp,
                (maxHeight - 24.dp) * detailAspect
            )

            val detailCoverTitle = item.name.trim()
                .removeSuffix(".txt")
                .removeSuffix(".TXT")
                .trim()
                .ifBlank { "未命名小说" }
            val detailTitleBaseSp = (coverWidth.value * 0.095f).coerceIn(16f, 34f)
            val detailTitleFactor = when {
                detailCoverTitle.length > 80 -> 0.58f
                detailCoverTitle.length > 55 -> 0.68f
                detailCoverTitle.length > 35 -> 0.80f
                detailCoverTitle.length > 18 -> 0.92f
                else -> 1f
            }
            val detailTitleFontSize = (detailTitleBaseSp * detailTitleFactor).sp

            val coverBlock: @Composable () -> Unit = {
                Box(
                    Modifier
                        .width(coverWidth)
                        .aspectRatio(detailAspect)
                        .then(
                            when {
                                kind == MediaKind.NOVEL -> Modifier
                                    .shadow(9.dp, RectangleShape)
                                    .background(
                                        Brush.verticalGradient(
                                            listOf(Color(0xFFFFF8EA), Color(0xFFEED9B8))
                                        ),
                                        RectangleShape
                                    )
                                    .border(1.dp, Color(0x552F6BD8), RectangleShape)
                                    .padding(horizontal = 22.dp, vertical = 24.dp)
                                kind.isVideo && woodDetailStyle -> Modifier
                                    .shadow(9.dp, RectangleShape)
                                    .background(Color(0xFF111111), RectangleShape)
                                else -> Modifier.background(MaterialTheme.colorScheme.surfaceVariant)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (kind == MediaKind.NOVEL) {
                        Text(
                            detailCoverTitle,
                            color = Color(0xFF173B7A),
                            fontWeight = FontWeight.Bold,
                            fontSize = detailTitleFontSize,
                            lineHeight = detailTitleFontSize * 1.3f,
                            textAlign = TextAlign.Center,
                            maxLines = 10,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else if (kind.isVideo && coverReady && cover != null && cover.isFile) {
                        AsyncImage(
                            model = ImageRequest.Builder(context).data(cover)
                                .memoryCacheKey("${cover.absolutePath}:${cover.lastModified()}")
                                .build(),
                            contentDescription = item.name,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                    } else if (kind.isVideo) {
                        Text(
                            kind.placeholder,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (woodDetailStyle) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            item.name,
                            modifier = Modifier.padding(horizontal = 16.dp),
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            val infoBlock: @Composable () -> Unit = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    // 长按可选中其中一部分复制（不再放"复制"整名按钮）；点别处取消选中。
                    key(clearSelectionKey) { SelectionContainer(Modifier.fillMaxWidth()) {
                        Text(
                            item.name,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (author.isBlank()) "作者：未填写" else "作者：$author",
                            modifier = if (author.isNotBlank()) {
                                Modifier.clickable { onOpenAuthor(author) }
                            } else {
                                Modifier
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = if (author.isNotBlank()) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        TextButton(onClick = { authorEditorOpen = true }) { Text("编辑") }
                    }
                    if (chapterText != null) {
                        Text(
                            chapterText,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (views != null) {
                        // 跟漫画详情页一致：小眼睛 + 数值。
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            EyeIcon(
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                "$views",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    // 小说不显示文件格式（TXT），视频/音乐继续显示时长。
                    if (kind != MediaKind.NOVEL) {
                        Text(
                            "时长：" + (durationMs?.let { formatDuration(it) } ?: "读取中…"),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Spacer(Modifier.height(4.dp))
                    Text(
                        "标签",
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (tags.isEmpty()) {
                        Text(
                            "未添加标签",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            tags.forEach { tag ->
                                Surface(
                                    shape = RectangleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer
                                ) {
                                    Text(
                                        tag,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                            }
                        }
                    }
                    OutlinedButton(onClick = { tagEditorOpen = true }, shape = RectangleShape) { Text("管理标签") }

                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onStart,
                        shape = RectangleShape,
                        modifier = Modifier.height(52.dp)
                    ) {
                        Text(kind.startLabel, style = MaterialTheme.typography.titleMedium)
                    }
                }
            }

            if (wide) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    coverBlock()
                    Box(Modifier.weight(1f)) { infoBlock() }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    coverBlock()
                    Box(Modifier.fillMaxWidth()) { infoBlock() }
                }
            }
        }
    }
}
@Composable
private fun WoodNovelCard(
    name: String,
    maxCover: DpSize,
    onClick: () -> Unit
) {
    val cardWood = painterResource(R.drawable.shelf_wood)
    val coverWidth = minOf(maxCover.width, maxCover.height * 0.72f)
    val coverHeight = coverWidth / 0.72f
    val coverTitle = name.trim()
        .removeSuffix(".txt")
        .removeSuffix(".TXT")
        .trim()
        .ifBlank { "未命名小说" }
    // 文件名长短差异很大：按封面宽度和标题长度收字号，尽量让书名在文字封面里多显示几行。
    val baseTitleSp = (coverWidth.value * 0.105f).coerceIn(12f, 23f)
    val lengthFactor = when {
        coverTitle.length > 60 -> 0.62f
        coverTitle.length > 40 -> 0.72f
        coverTitle.length > 24 -> 0.84f
        coverTitle.length > 12 -> 0.94f
        else -> 1f
    }
    val titleFontSize = (baseTitleSp * lengthFactor).sp

    Column(
        Modifier
            .fillMaxWidth()
            .drawBehind { with(cardWood) { draw(size) } }
            .clickable(onClick = onClick)
            .padding(top = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .width(coverWidth)
                .height(coverHeight)
                .shadow(7.dp, RectangleShape)
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFFFFF8EA), Color(0xFFEED9B8))
                    ),
                    RectangleShape
                )
                .border(1.dp, Color(0x552F6BD8), RectangleShape)
                .padding(horizontal = 12.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = coverTitle,
                color = Color(0xFF173B7A),
                fontWeight = FontWeight.Bold,
                fontSize = titleFontSize,
                lineHeight = titleFontSize * 1.28f,
                textAlign = TextAlign.Center,
                maxLines = 8,
                overflow = TextOverflow.Ellipsis
            )
        }
        ShelfPlank(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(
                name,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium.copy(
                    shadow = Shadow(Color(0x66000000), blurRadius = 4f)
                ),
                fontWeight = FontWeight.Medium,
                color = Color.White
            )
        }
    }
}
@Composable
private fun WoodVideoCard(
    item: MediaItem,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val cardWood = painterResource(R.drawable.shelf_wood)
    val cover = remember(item.key) { videoCoverFile(context, item) }
    var coverReady by remember(item.key) { mutableStateOf(cover.isFile) }
    var coverAspect by remember(item.key) { mutableStateOf<Float?>(null) }
    var durationMs by remember(item.key) { mutableStateOf(mediaDurationCache[item.key]) }

    LaunchedEffect(item.key) {
        withContext(Dispatchers.IO) {
            if (!cover.isFile) {
                runCatching { ensureVideoCover(context, item) }
            }
            val duration = mediaDurationCache[item.key]
                ?: runCatching { probeMediaDuration(context, item) }.getOrNull()
                    ?.also { if (it > 0) mediaDurationCache[item.key] = it }
            coverReady = cover.isFile
            coverAspect = bitmapAspect(cover)
            durationMs = duration
        }
    }

    val topGap = 12.dp
    val plankH = 52.dp
    // 封面尚未解析时先按横版卡位布局，避免首帧高度异常。
    val aspect = coverAspect
    val portraitVideo = aspect != null && aspect < 0.95f

    Column(
        Modifier
            .fillMaxWidth()
            .drawBehind { with(cardWood) { draw(size) } }
            .clickable(onClick = onClick)
            .padding(top = topGap),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp)
        ) {
            // 所有横版视频使用同一个 16:9 画面高度；竖版视频占两个横版卡片总高度。
            val horizontalImageH = maxWidth * 9f / 16f
            val imageH = if (portraitVideo) {
                horizontalImageH * 2f + topGap + plankH
            } else {
                horizontalImageH
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(imageH)
                    .shadow(7.dp, RectangleShape)
                    .background(Color(0xFF111111)),
                contentAlignment = Alignment.Center
            ) {
                if (coverReady && cover.isFile) {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(cover)
                            .memoryCacheKey("${cover.absolutePath}:${cover.lastModified()}")
                            .build(),
                        contentDescription = item.name,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Text(
                        "视频",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 22.sp
                    )
                }
                durationMs?.takeIf { it > 0 }?.let { duration ->
                    Surface(
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                        color = Color.Black.copy(alpha = 0.68f),
                        shape = RectangleShape
                    ) {
                        Text(
                            formatDurationLabel(duration),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 13.sp,
                            color = Color.White
                        )
                    }
                }
            }
        }
        ShelfPlank(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(
                item.name,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium.copy(
                    shadow = Shadow(Color(0x66000000), blurRadius = 4f)
                ),
                fontWeight = FontWeight.Medium,
                color = Color.White
            )
        }
    }
}

/** 视频/动漫合集卡片：多部同名视频叠放，右上角显示“N部”，点击进入合集列表。 */
@Composable
private fun WoodVideoGroupCard(
    group: MediaGroup,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val cardWood = painterResource(R.drawable.shelf_wood)
    val members = remember(group.key) { group.items.take(4) }
    val files = remember(group.key) { members.map { videoCoverFile(context, it) } }
    var ready by remember(group.key) { mutableStateOf(files.all { it.isFile }) }

    LaunchedEffect(group.key) {
        if (!ready) {
            withContext(Dispatchers.IO) {
                members.forEach { runCatching { ensureVideoCover(context, it) } }
            }
            ready = files.all { it.isFile }
        }
    }

    val topGap = 12.dp
    Column(
        Modifier
            .fillMaxWidth()
            .drawBehind { with(cardWood) { draw(size) } }
            .clickable(onClick = onClick)
            .padding(top = topGap),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp)
        ) {
            // 与横版视频卡片保持同样高度，合集不会把书架行高撑乱。
            val horizontalImageH = maxWidth * 9f / 16f
            val peek = 5.dp
            val backCount = (files.size - 1).coerceAtLeast(0)
            val mainWidth = maxWidth - peek * backCount
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(horizontalImageH)
                    .shadow(7.dp, RectangleShape)
            ) {
                for (index in backCount downTo 1) {
                    Box(
                        Modifier
                            .width(mainWidth + peek * index)
                            .fillMaxHeight()
                            .background(Color(0xFF111111))
                    ) {
                        if (ready && files[index].isFile) {
                            AsyncImage(
                                model = files[index],
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                                alignment = Alignment.CenterEnd
                            )
                        }
                    }
                }
                Box(
                    Modifier
                        .width(mainWidth)
                        .fillMaxHeight()
                        .background(Color(0xFF111111)),
                    contentAlignment = Alignment.Center
                ) {
                    if (ready && files[0].isFile) {
                        AsyncImage(
                            model = files[0],
                            contentDescription = group.name,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                    } else {
                        Text(
                            "视频",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 22.sp
                        )
                    }
                }
                Surface(
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                    color = Color.Black.copy(alpha = 0.78f),
                    shape = RectangleShape
                ) {
                    Text(
                        "${group.items.size}部",
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 14.sp,
                        color = Color.White
                    )
                }
            }
        }
        ShelfPlank(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(
                group.name,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium.copy(
                    shadow = Shadow(Color(0x66000000), blurRadius = 4f)
                ),
                fontWeight = FontWeight.Medium,
                color = Color.White
            )
        }
    }
}

/** 视频/动漫合集列表页：列出合集内各部的封面，点某部进入详情。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MediaVideoCollectionScreen(
    group: MediaGroup,
    onBack: () -> Unit,
    onOpen: (MediaItem) -> Unit,
    onMenu: () -> Unit
) {
    val context = LocalContext.current
    BackHandler { onBack() }
    DisposableEffect(Unit) {
        val activityWindow = (context as? android.app.Activity)?.window
        val controller = activityWindow?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, it.decorView)
        }
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        activityWindow?.navigationBarColor = android.graphics.Color.rgb(0x2F, 0x6B, 0xD8)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            activityWindow?.isNavigationBarContrastEnforced = false
        }
        onDispose {
            activityWindow?.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                activityWindow?.isNavigationBarContrastEnforced = true
            }
            controller?.isAppearanceLightStatusBars = true
            controller?.isAppearanceLightNavigationBars = true
        }
    }
    Scaffold(
        containerColor = ShelfBarBlue,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = ShelfBarBlue,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                    actionIconContentColor = Color.White
                ),
                title = {
                    Text(
                        "${group.name}（${group.items.size}）",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onMenu) {
                        Icon(Icons.Default.Menu, contentDescription = "主菜单")
                    }
                }
            )
        }
    ) { padding ->
        val collectionWood = painterResource(R.drawable.shelf_wood)
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .drawBehind { with(collectionWood) { draw(size) } }
        ) {
            val portrait = maxWidth < maxHeight
            // 与视频/动漫书架一致：竖屏每行 2 个，横屏每行 3 个。
            val columns = if (portrait) 2 else 3
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Fixed(columns),
                modifier = Modifier.fillMaxSize(),
                verticalItemSpacing = 0.dp,
                horizontalArrangement = Arrangement.spacedBy(0.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                items(group.items, key = { it.key }) { item ->
                    WoodVideoCard(item = item, onClick = { onOpen(item) })
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NovelWoodShelf(
    kind: MediaKind,
    items: List<MediaItem>,
    videoGroups: List<MediaGroup> = emptyList(),
    headerCount: Int = items.size,
    allTags: List<String>,
    selectedTags: Set<String>,
    onClearTags: () -> Unit,
    onToggleTag: (String) -> Unit,
    onReset: () -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    searchOpen: Boolean,
    onToggleSearch: () -> Unit,
    loading: Boolean,
    message: String?,
    folderUri: Uri?,
    onMenu: () -> Unit,
    onPickFolder: () -> Unit,
    onRescan: () -> Unit,
    onOpen: (MediaItem) -> Unit
) {
    val context = LocalContext.current
    // 蓝栏和标签/搜索区共用一个滚动偏移，上滑整体隐藏、下滑整体显示。
    val headerScroll = remember { ShelfHeaderScrollState() }
    var openGroupKey by remember { mutableStateOf<String?>(null) }
    val openGroup = if (kind.isVideo) videoGroups.firstOrNull { it.key == openGroupKey } else null
    if (openGroup != null) {
        MediaVideoCollectionScreen(
            group = openGroup,
            onBack = { openGroupKey = null },
            onOpen = onOpen,
            onMenu = onMenu
        )
        return
    }

    // 点搜索后还没输入关键字就向下滑列表：自动收起搜索框。
    // 用 snapshotFlow 监听而不是在组合里读状态，避免滚动时每个 tick 都重组整个书架。
    val curSearchOpen by rememberUpdatedState(searchOpen)
    val curQuery by rememberUpdatedState(query)
    val curToggleSearch by rememberUpdatedState(onToggleSearch)
    LaunchedEffect(headerScroll) {
        snapshotFlow { headerScroll.downScrollTick }.collect { tick ->
            if (tick > 0 && curSearchOpen && curQuery.isBlank()) curToggleSearch()
        }
    }

    val density = LocalDensity.current
    val statusBarDp = with(density) {
        androidx.compose.foundation.layout.WindowInsets.statusBars.getTop(density).toDp()
    }
    val navBarDp = with(density) {
        androidx.compose.foundation.layout.WindowInsets.navigationBars.getBottom(density).toDp()
    }
    val fixedTopBarDp = 64.dp
    var tagsHeightPx by remember { mutableIntStateOf(0) }
    SideEffect {
        val fixedHeaderPx = with(density) {
            (statusBarDp + fixedTopBarDp).roundToPx()
        }
        val totalHeaderPx = fixedHeaderPx + tagsHeightPx
        headerScroll.heightPx = totalHeaderPx
        headerScroll.offsetPx = headerScroll.offsetPx
            .coerceIn(-totalHeaderPx.toFloat(), 0f)
    }

    // 原生 RecyclerView 书架：滚动、绘制都在原生层完成，不再走 Compose 网格。
    val videoController = remember { VideoShelfController(context, headerScroll) }
    val novelController = remember { NovelShelfController(context, headerScroll) }
    DisposableEffect(kind.isVideo) {
        onDispose {
            videoController.detach()
            novelController.detach()
        }
    }
    val nativeScrollTop: () -> Unit = {
        if (kind.isVideo) videoController.scrollToTop() else novelController.scrollToTop()
    }

    Scaffold(
        containerColor = ShelfWood,
        topBar = {
            Box(
                Modifier.graphicsLayer {
                    translationY = headerScroll.offsetPx
                }
            ) {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = ShelfBarBlue,
                        titleContentColor = Color.White,
                        navigationIconContentColor = Color.White,
                        actionIconContentColor = Color.White
                    ),
                    title = { Text("${kind.title}（$headerCount）", fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = onMenu) {
                            Icon(Icons.Default.Menu, contentDescription = "主菜单")
                        }
                    },
                    actions = {
                        IconButton(onClick = onToggleSearch) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = "搜索名称或标签",
                                tint = Color.White
                            )
                        }
                        TextButton(
                            onClick = onRescan,
                            colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                        ) { Text("重新扫描") }
                    }
                )
            }
        }
    ) { padding ->
        if (folderUri == null) {
            MediaEmptyHint(
                title = kind.emptyTitle,
                buttonText = kind.emptyButton,
                onPick = onPickFolder,
                modifier = Modifier.padding(padding)
            )
        } else {
            val shelfWoodBg = painterResource(R.drawable.shelf_wood)
            Box(
                Modifier
                    .fillMaxSize()
                    .then(
                        if (kind.isVideo) {
                            // 视频/动漫最后一行及末尾的空档也铺满木纹书架背景，不露纯色底。
                            Modifier.drawBehind { with(shelfWoodBg) { draw(size) } }
                        } else {
                            Modifier.background(ShelfWood)
                        }
                    )
            ) {
                if (items.isEmpty()) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(top = statusBarDp + fixedTopBarDp + with(density) { tagsHeightPx.toDp() }, bottom = navBarDp)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            message ?: if (loading) "正在扫描${kind.title}…" else "还没有${kind.title}。",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val headerPx = with(density) {
                            (statusBarDp + fixedTopBarDp).roundToPx()
                        } + tagsHeightPx
                        val bottomPadPx = with(density) { navBarDp.roundToPx() }
                        val portraitShelf = maxWidth < maxHeight
                        val widthPx = constraints.maxWidth
                        val heightPx = constraints.maxHeight
                        val d = density.density
                        if (kind.isVideo) {
                            val columns = if (portraitShelf) 2 else 3
                            val colW = (widthPx / columns).coerceAtLeast(1)
                            val topGap = (12f * d).roundToInt()
                            val plankH = (52f * d).roundToInt()
                            val inner = (9f * d).roundToInt()
                            val innerW = (colW - inner * 2).coerceAtLeast(1)
                            val horizH = (innerW * 9f / 16f).roundToInt().coerceAtLeast(1)
                            val spec = remember(columns, widthPx, heightPx, headerPx, bottomPadPx) {
                                VideoShelfSpec(colW, topGap, plankH, inner, innerW, horizH)
                            }
                            AndroidView(
                                factory = { ctx ->
                                    RecyclerView(ctx).also { rv -> videoController.attach(rv) }
                                },
                                update = { _ ->
                                    videoController.update(
                                        groups = videoGroups,
                                        spec = spec,
                                        newColumns = columns,
                                        headerPx = headerPx,
                                        bottomPad = bottomPadPx,
                                        onOpenItem = { item -> onOpen(item) },
                                        onOpenGroup = { g -> openGroupKey = g.key }
                                    )
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            val columns = if (portraitShelf) 4 else 5
                            val cellW = (widthPx / columns).coerceAtLeast(1)
                            val topGap = (12f * d).roundToInt()
                            val plankH = (52f * d).roundToInt()
                            val shelfHpx = (heightPx - headerPx - bottomPadPx).coerceAtLeast(1)
                            val spec = remember(columns, widthPx, heightPx, headerPx, bottomPadPx) {
                                val ch: Int = if (!portraitShelf) {
                                    ((shelfHpx - topGap * 2 - plankH * 2) / 2)
                                        .coerceAtLeast((72f * d).roundToInt())
                                } else {
                                    (cellW / 0.72f).roundToInt().coerceAtLeast(1)
                                }
                                val cw = (ch * 0.72f)
                                    .coerceAtMost(cellW - (18f * d))
                                    .roundToInt()
                                    .coerceAtLeast(1)
                                ShelfCellSpec(cw, ch, plankH, topGap, cellW)
                            }
                            val fillerCount = (columns - items.size % columns) % columns
                            AndroidView(
                                factory = { ctx ->
                                    RecyclerView(ctx).also { rv -> novelController.attach(rv) }
                                },
                                update = { _ ->
                                    novelController.update(
                                        items = items,
                                        fillers = fillerCount,
                                        spec = spec,
                                        newColumns = columns,
                                        headerPx = headerPx,
                                        bottomPad = bottomPadPx,
                                        onOpen = { item -> onOpen(item) }
                                    )
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }

                if (loading) {
                    Column(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .offset { IntOffset(0, headerScroll.visibleHeightPx.roundToInt()) }
                    ) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            "正在扫描${kind.title}…",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .background(Color.White.copy(alpha = 0.88f))
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                }

                Column(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .graphicsLayer {
                            translationY = headerScroll.offsetPx
                        }
                        .padding(top = statusBarDp + fixedTopBarDp)
                        .onSizeChanged { size ->
                            if (size.height > 0) tagsHeightPx = size.height
                        }
                        .clipToBounds()
                        .background(Color.White)
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = selectedTags.isEmpty(),
                                onClick = {
                                    if (selectedTags.isNotEmpty()) nativeScrollTop()
                                    onClearTags()
                                },
                                label = { Text(ALL_TAGS) },
                                shape = RectangleShape
                            )
                            allTags.forEach { tag ->
                                selectedTags.let { sel ->
                                    FilterChip(
                                        selected = tag in sel,
                                        onClick = {
                                            nativeScrollTop()
                                            onToggleTag(tag)
                                        },
                                        label = { Text(tag) },
                                        shape = RectangleShape
                                    )
                                }
                            }
                            AssistChip(
                                onClick = {
                                    nativeScrollTop()
                                    onReset()
                                },
                                label = { Text("重置") },
                                shape = RectangleShape
                            )
                        }
                    }

                    if (searchOpen) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = onQueryChange,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 8.dp),
                            singleLine = true,
                            placeholder = { Text("搜索${kind.title}、作者或标签") },
                            trailingIcon = {
                                if (query.isNotEmpty()) {
                                    TextButton(onClick = { onQueryChange("") }) { Text("清除") }
                                }
                            }
                        )
                    }
                }

                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(navBarDp)
                        .background(ShelfBarBlue)
                )
            }
        }
    }
}