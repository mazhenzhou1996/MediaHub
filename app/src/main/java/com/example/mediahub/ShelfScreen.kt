package com.example.mediahub

import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.File

// 漫画书架配色：顶栏蓝色、标签带白色、网格原木木质色。
internal val ShelfBarBlue = Color(0xFF2F6BD8)
internal val ShelfWood = Color(0xFFDDBE8E)

private enum class ShelfSection(val title: String) {
    COMIC("漫画"),
    ANIME("动漫"),
    VIDEO("AV"),
    NOVEL("小说"),
    MUSIC("音乐"),
    AUDIOBOOK("有声书"),
    ASMR("ASMR")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ComicShelfApp(openFolderPicker: ((Uri?) -> Unit) -> Unit) {    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val prefs = remember {
        context.getSharedPreferences(PREFS_NAME, 0).also { migrateLegacyKeys(it) }
    }
    var folderUri by remember { mutableStateOf(prefs.getString(KEY_FOLDER_URI, null)?.let(Uri::parse)) }
    var videoFolderUri by remember { mutableStateOf(prefs.getString(KEY_FOLDER_URI_VIDEO, null)?.let(Uri::parse)) }
    var animeFolderUri by remember { mutableStateOf(prefs.getString(KEY_FOLDER_URI_ANIME, null)?.let(Uri::parse)) }
    var novelFolderUri by remember { mutableStateOf(prefs.getString(KEY_FOLDER_URI_NOVEL, null)?.let(Uri::parse)) }
    var musicFolderUri by remember { mutableStateOf(prefs.getString(KEY_FOLDER_URI_MUSIC, null)?.let(Uri::parse)) }
    var audiobookFolderUri by remember { mutableStateOf(prefs.getString(KEY_FOLDER_URI_AUDIOBOOK, null)?.let(Uri::parse)) }
    var asmrFolderUri by remember { mutableStateOf(prefs.getString(KEY_FOLDER_URI_ASMR, null)?.let(Uri::parse)) }
    var generalOrientation by remember { mutableStateOf(generalOrientationMode(prefs)) }
    var comics by remember { mutableStateOf(LibraryCache.loadComics(context)) }
    val tagsByComic = remember { mutableStateMapOf<String, List<String>>() }
    val authorByComic = remember { mutableStateMapOf<String, String>() }
    var selectedTags by remember { mutableStateOf<Set<String>>(emptySet()) }
    var query by remember { mutableStateOf("") }
    var queryInput by rememberSaveable { mutableStateOf("") }
    // 顶栏放大镜：展开/收起书名+标签搜索框。
    var comicSearchOpen by rememberSaveable { mutableStateOf(false) }
    // 滚动位置提升到最外层：打开详情/阅读器时书架子树会被销毁，状态不能跟着丢。
    // 浏览数：打开阅读器算一次，存本地。
    val comicViews = remember { mutableStateMapOf<String, Int>() }
    fun bumpComicViews(comic: Comic) {
        val value = (comicViews[comic.key] ?: 0) + 1
        comicViews[comic.key] = value
        prefs.edit().putInt("cviews_${comic.key}", value).apply()
    }
    // 启动/重扫后把历史浏览数读回来。
    LaunchedEffect(comics) {
        comics.forEach { comic ->
            if (!comicViews.containsKey(comic.key)) {
                comicViews[comic.key] = prefs.getInt("cviews_${comic.key}", 0)
            }
        }
    }
    val comicGridState = rememberLazyGridState()
    // 横屏也改成上下滚动（6 列），不再左右翻页；位置同样提升到最外层。
    val comicLandscapeGridState = rememberLazyGridState()
    // 用 URI 字符串保存导航状态：旋转屏幕或进程重建后能回到原来的详情/阅读页。
    var detailUri by rememberSaveable { mutableStateOf<String?>(null) }
    var readerUri by rememberSaveable { mutableStateOf<String?>(null) }
    var collectionKey by rememberSaveable { mutableStateOf<String?>(null) }
    var showSettingsScreen by rememberSaveable { mutableStateOf(false) }
    var sectionName by rememberSaveable { mutableStateOf(ShelfSection.COMIC.name) }
    val section = runCatching { ShelfSection.valueOf(sectionName) }.getOrDefault(ShelfSection.COMIC)
    // 下滑翻看时顶栏和标签一起收起，把屏幕让给书架；回到顶部自动展开。
    val landscapeNow = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }
    val activeComicGrid = if (landscapeNow) comicLandscapeGridState else comicGridState
    // 蓝栏和标签区使用同一个滚动偏移整体折叠，避免分别动画造成缝隙。
    val headerScroll = remember { ShelfHeaderScrollState() }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var scanToken by remember { mutableStateOf(0) }
    var menuOpen by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(generalOrientation, readerUri) {
        if (readerUri == null) applyOrientationMode(context, generalOrientation)
    }

    // 全局音乐播放器：切换页面后继续播放。
    val musicPlayback = remember { MusicPlayback(context, prefs) }
    var musicExpanded by rememberSaveable { mutableStateOf(false) }
    val audiobookPlayback = remember { MusicPlayback(context, prefs) }
    val asmrPlayback = remember { MusicPlayback(context, prefs) }
    DisposableEffect(musicPlayback, audiobookPlayback, asmrPlayback) {
        onDispose {
            musicPlayback.release()
            audiobookPlayback.release()
            asmrPlayback.release()
        }
    }
    LaunchedEffect(musicPlayback.playing, musicPlayback.prepared) {
        while (musicPlayback.prepared && musicPlayback.playing) {
            musicPlayback.refreshPosition()
            delay(500)
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    // 漫画顶栏是蓝色，状态栏图标改用浅色；进入全屏阅读器时把系统栏控制权交给阅读器。
    val comicBarsActive = readerUri == null
    DisposableEffect(comicBarsActive) {
        val activityWindow = (context as? android.app.Activity)?.window
        val controller = activityWindow?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, it.decorView)
        }
        if (comicBarsActive) {
            controller?.isAppearanceLightStatusBars = false
            // 底部系统导航条直接使用书架蓝，避免浅色系统条破坏整体效果。
            activityWindow?.navigationBarColor = android.graphics.Color.rgb(0x2F, 0x6B, 0xD8)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                activityWindow?.isNavigationBarContrastEnforced = false
            }
            controller?.isAppearanceLightNavigationBars = false
        } else {
            activityWindow?.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                activityWindow?.isNavigationBarContrastEnforced = false
            }
        }
        onDispose {
            controller?.isAppearanceLightStatusBars = true
            controller?.isAppearanceLightNavigationBars = true
            activityWindow?.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                activityWindow?.isNavigationBarContrastEnforced = true
            }
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP &&
                !prefs.getBoolean("music_background_play", true)
            ) {
                musicPlayback.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun tagsFor(comic: Comic): List<String> = tagsByComic[canonicalComicId(comic.uri)].orEmpty()

    fun authorFor(comic: Comic): String = authorByComic[canonicalComicId(comic.uri)].orEmpty()

    fun updateTags(comic: Comic, newTags: List<String>) {
        val cleaned = newTags.map(String::trim).filter { it.isNotEmpty() }.distinct()
        val id = canonicalComicId(comic.uri)
        tagsByComic[id] = cleaned
        writeTags(prefs, comic.uri, cleaned)
        val author = authorByComic[id].orEmpty()
        scope.launch(Dispatchers.IO) {
            MetaStore.write(context, comic.uri, comic.fileName, FileMeta(cleaned, author))
        }
    }

    fun updateAuthor(comic: Comic, author: String) {
        val id = canonicalComicId(comic.uri)
        authorByComic[id] = author
        scope.launch(Dispatchers.IO) {
            MetaStore.write(
                context,
                comic.uri,
                comic.fileName,
                FileMeta(tagsByComic[id].orEmpty(), author)
            )
        }
    }

    fun pickFolder() {
        openFolderPicker { uri ->
            if (uri != null) {
                folderUri = uri
                prefs.edit().putString(KEY_FOLDER_URI, uri.toString()).apply()
                scanToken++
            }
        }
    }

    fun pickMediaFolder(key: String, onPicked: (Uri) -> Unit) {
        openFolderPicker { uri ->
            if (uri != null) {
                prefs.edit().putString(key, uri.toString()).apply()
                onPicked(uri)
            }
        }
    }

    LaunchedEffect(folderUri, scanToken) {
        val uri = folderUri ?: return@LaunchedEffect
        // 缓存优先：不是手动重扫、且缓存对应的就是这个文件夹时，直接用缓存，
        // 切回漫画分区不再整目录重扫（这是"切分区卡一下"的另一半原因）。
        if (scanToken == 0 && comics.isNotEmpty() &&
            LibraryCache.folderOf(context, "comics") == uri.toString()
        ) {
            comics.forEach { tagsByComic[canonicalComicId(it.uri)] = readTags(prefs, it.uri) }
            loading = false
            return@LaunchedEffect
        }
        loading = true
        message = null
        try {
            val found = withContext(Dispatchers.IO) {
                scanZipFiles(context, uri).also { list ->
                    pruneCaches(context, list.map { it.key }.toSet())
                }
            }
            comics = found
            withContext(Dispatchers.IO) {
                LibraryCache.saveComics(context, found)
                LibraryCache.saveFolder(context, "comics", uri)
            }
            // SharedPreferences 和侧车文件读取也放到 IO，避免大量漫画时点击扫描后主线程连续读盘。
            val metadata = withContext(Dispatchers.IO) {
                found.map { comic ->
                    val storedTags = readTags(prefs, comic.uri)
                    val meta = runCatching {
                        MetaStore.read(context, comic.uri, comic.fileName)
                    }.getOrNull()
                    Triple(canonicalComicId(comic.uri), storedTags, meta)
                }
            }
            tagsByComic.clear()
            authorByComic.clear()
            metadata.forEach { (id, storedTags, meta) ->
                tagsByComic[id] = meta?.tags?.takeIf { it.isNotEmpty() } ?: storedTags
                if (meta?.author?.isNotBlank() == true) authorByComic[id] = meta.author
            }
            if (found.isEmpty()) message = "这个文件夹第一层没有 ZIP 文件。"
        } catch (e: SecurityException) {
            comics = emptyList()
            tagsByComic.clear()
            message = "没有访问该文件夹的权限，请重新选择文件夹。"
        } catch (e: Exception) {
            comics = emptyList()
            tagsByComic.clear()
            message = "扫描失败：${e.message ?: "未知错误"}"
        } finally {
            loading = false
        }
    }

    val allTags = tagsByComic.values.flatten().distinct().sorted()
    LaunchedEffect(allTags) {
        // 标签被删除后，清掉已不存在的选中项。
        selectedTags = selectedTags.intersect(allTags.toSet())
    }

    val needle = query.trim()
    val groups = remember(comics) { groupComics(comics) }

    // 点搜索后还没输入关键字就向下滑书架：自动收起搜索框。
    // 不能用 LaunchedEffect(downScrollTick)：在组合里读这个状态会让整个书架每次 tick 都重组。
    // 改用 snapshotFlow 在协程里监听，滚动时零重组。
    val curSearchOpen by rememberUpdatedState(comicSearchOpen)
    val curQuery by rememberUpdatedState(query)
    val curQueryInput by rememberUpdatedState(queryInput)
    val curKeyboard by rememberUpdatedState(keyboard)
    LaunchedEffect(headerScroll) {
        snapshotFlow { headerScroll.downScrollTick }.collect { tick ->
            if (tick > 0 && curSearchOpen && curQuery.isBlank() && curQueryInput.isBlank()) {
                comicSearchOpen = false
                curKeyboard?.hide()
            }
        }
    }

    fun comicMatches(comic: Comic): Boolean {
        val comicTags = tagsFor(comic)
        val comicAuthor = authorFor(comic)
        // 选中多个标签时取交集：必须同时拥有所选的每一个标签。
        val tagMatches = selectedTags.isEmpty() || selectedTags.all { it in comicTags }
        val textMatches = needle.isEmpty() ||
            comic.name.contains(needle, ignoreCase = true) ||
            comicTags.any { it.contains(needle, ignoreCase = true) } ||
            comicAuthor.contains(needle, ignoreCase = true)
        return tagMatches && textMatches
    }

    // 合集内任意一部符合条件就显示整个合集；排序按合集里最高浏览量的那本，从高到低。
    val visibleGroups = groups.filter { group ->
        // 注意：needle 为空时 contains("") 恒为真，会把标签筛选整个短路掉，必须先判空。
        (needle.isNotEmpty() && group.name.contains(needle, ignoreCase = true)) ||
            group.comics.any(::comicMatches)
    }.sortedByDescending { group ->
        group.comics.maxOfOrNull { comicViews[it.key] ?: 0 } ?: 0
    }

    val readerComic = comics.firstOrNull { it.uri.toString() == readerUri }
    if (readerComic != null) {
        ComicReaderScreen(comic = readerComic, prefs = prefs, onBack = { readerUri = null })
        return
    }

    val detailComic = comics.firstOrNull { it.uri.toString() == detailUri }
    // 详情页/合集页点标签：直接回到书架并按该标签筛选，同时滚回顶部。
    val jumpToTag: (String) -> Unit = { tag ->
        detailUri = null
        collectionKey = null
        query = ""
        queryInput = ""
        selectedTags = setOf(tag)
        scope.launch { runCatching { comicGridState.scrollToItem(0) } }
    }
    // 详情页点作者：清掉标签筛选，回到书架按作者名搜索并展开搜索框。
    val jumpToAuthor: (String) -> Unit = { authorName ->
        detailUri = null
        collectionKey = null
        selectedTags = emptySet()
        query = authorName
        queryInput = authorName
        comicSearchOpen = true
        scope.launch { runCatching { activeComicGrid.scrollToItem(0) } }
    }
    // 标签栏“重置”：清除标签筛选和关键字搜索，并收起搜索框。
    val resetComicFilters: () -> Unit = {
        selectedTags = emptySet()
        query = ""
        queryInput = ""
        comicSearchOpen = false
        keyboard?.hide()
    }
    if (detailComic != null) {
        Box(Modifier.fillMaxSize()) {
            ComicDetailScreen(
                comic = detailComic,
                tags = tagsFor(detailComic),
                author = authorFor(detailComic),
                views = comicViews[detailComic.key] ?: 0,
                onBack = { detailUri = null },
                onRead = {
                    bumpComicViews(detailComic)
                    readerUri = detailUri
                },
                onAddTag = { updateTags(detailComic, tagsFor(detailComic) + it) },
                onRemoveTag = { updateTags(detailComic, tagsFor(detailComic) - it) },
                onEditAuthor = { updateAuthor(detailComic, it) },
                onOpenAuthor = jumpToAuthor,
                onOpenTag = jumpToTag,
                onMenu = { menuOpen = true }
            )
            MainMenuOverlay(
                open = menuOpen,
                showSettings = showSettingsScreen,
                section = section,
                onClose = { menuOpen = false },
                onSelectSection = { selected ->
                    sectionName = selected.name
                    showSettingsScreen = false
                    detailUri = null
                    collectionKey = null
                    menuOpen = false
                },
                onOpenSettings = {
                    showSettingsScreen = true
                    detailUri = null
                    collectionKey = null
                    menuOpen = false
                }
            )
        }
        return
    }

    val collectionGroup = groups.firstOrNull { it.key == collectionKey }
    if (collectionGroup != null) {
        Box(Modifier.fillMaxSize()) {
            // 合集内部也按浏览量从高到低排。
            ComicCollectionScreen(
                group = collectionGroup.copy(
                    comics = collectionGroup.comics.sortedByDescending { comicViews[it.key] ?: 0 }
                ),
                tagsFor = ::tagsFor,
                onBack = { collectionKey = null },
                onOpenComic = { detailUri = it.uri.toString() },
                onMenu = { menuOpen = true }
            )
            MainMenuOverlay(
                open = menuOpen,
                showSettings = showSettingsScreen,
                section = section,
                onClose = { menuOpen = false },
                onSelectSection = { selected ->
                    sectionName = selected.name
                    showSettingsScreen = false
                    detailUri = null
                    collectionKey = null
                    menuOpen = false
                },
                onOpenSettings = {
                    showSettingsScreen = true
                    detailUri = null
                    collectionKey = null
                    menuOpen = false
                }
            )
        }
        return
    }

    Box(Modifier.fillMaxSize()) {
        // 主菜单改成"展开式浮层"：点菜单按钮展开，点浮层外面任意位置收起。
        Box(Modifier.fillMaxSize()) {
        if (showSettingsScreen) {
            Scaffold(
                containerColor = ShelfWood,
                topBar = {
                    TopAppBar(
                        title = { Text("设置", fontWeight = FontWeight.Bold) },
                        navigationIcon = {
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(Icons.Default.Menu, contentDescription = "主菜单")
                            }
                        }
                    )
                }
            ) { padding ->
                ShelfSettingsContent(
                    prefs = prefs,
                    generalOrientation = generalOrientation,
                    onGeneralOrientationChange = { mode ->
                        generalOrientation = mode
                        prefs.edit().putString(KEY_GENERAL_ORIENTATION, mode).apply()
                        applyOrientationMode(context, mode)
                    },
                    comicFolderUri = folderUri,
                    videoFolderUri = videoFolderUri,
                    animeFolderUri = animeFolderUri,
                    novelFolderUri = novelFolderUri,
                    musicFolderUri = musicFolderUri,
                    audiobookFolderUri = audiobookFolderUri,
                    asmrFolderUri = asmrFolderUri,
                    onPickComicFolder = ::pickFolder,
                    onPickVideoFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_VIDEO) { videoFolderUri = it }
                    },
                    onPickAnimeFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_ANIME) { animeFolderUri = it }
                    },
                    onPickNovelFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_NOVEL) { novelFolderUri = it }
                    },
                    onPickMusicFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_MUSIC) { musicFolderUri = it }
                    },
                    onPickAudiobookFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_AUDIOBOOK) { audiobookFolderUri = it }
                    },
                    onPickAsmrFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_ASMR) { asmrFolderUri = it }
                    },
                    modifier = Modifier.padding(padding)
                )
            }
        } else if (section != ShelfSection.COMIC) {
            when (section) {
                ShelfSection.ANIME -> VideoSection(
                    folderUri = animeFolderUri,
                    onPickFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_ANIME) { animeFolderUri = it }
                    },
                    onMenu = { menuOpen = true },
                    kind = MediaKind.ANIME,
                    cacheKey = "anime",
                    viewsPrefix = "aviews_",
                    emptyMessage = "这个文件夹第一层没有动漫文件。"
                )
                ShelfSection.VIDEO -> VideoSection(
                    folderUri = videoFolderUri,
                    onPickFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_VIDEO) { videoFolderUri = it }
                    },
                    onMenu = { menuOpen = true }
                )
                ShelfSection.NOVEL -> NovelSection(
                    folderUri = novelFolderUri,
                    onPickFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_NOVEL) { novelFolderUri = it }
                    },
                    onMenu = { menuOpen = true }
                )
                ShelfSection.MUSIC -> MusicSection(
                    folderUri = musicFolderUri,
                    onPickFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_MUSIC) { musicFolderUri = it }
                    },
                    onMenu = { menuOpen = true },
                    playback = musicPlayback
                )
                ShelfSection.AUDIOBOOK -> MusicSection(
                    folderUri = audiobookFolderUri,
                    onPickFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_AUDIOBOOK) { audiobookFolderUri = it }
                    },
                    onMenu = { menuOpen = true },
                    playback = audiobookPlayback,
                    kind = MediaKind.AUDIOBOOK,
                    cacheKey = "audiobook",
                    viewsPrefix = "abviews_",
                    emptyMessage = "这个文件夹第一层没有音频文件。"
                )
                ShelfSection.ASMR -> MusicSection(
                    folderUri = asmrFolderUri,
                    onPickFolder = {
                        pickMediaFolder(KEY_FOLDER_URI_ASMR) { asmrFolderUri = it }
                    },
                    onMenu = { menuOpen = true },
                    playback = asmrPlayback,
                    kind = MediaKind.ASMR,
                    cacheKey = "asmr",
                    viewsPrefix = "asviews_",
                    emptyMessage = "这个文件夹第一层没有音频文件。"
                )
                else -> Unit
            }
        } else {
            var appBarHeightPx by remember { mutableIntStateOf(0) }
            Scaffold(
                containerColor = ShelfWood,
                topBar = {
                    Box(
                        Modifier
                            .graphicsLayer {
                                translationY = headerScroll.offsetPx
                            }
                            .onSizeChanged { size ->
                                if (size.height > 0) appBarHeightPx = size.height
                            }
                    ) {
                    TopAppBar(
                        title = { Text("漫画（${visibleGroups.size}）", fontWeight = FontWeight.Bold) },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = ShelfBarBlue,
                            titleContentColor = Color.White,
                            navigationIconContentColor = Color.White,
                            actionIconContentColor = Color.White
                        ),
                        navigationIcon = {
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(Icons.Default.Menu, contentDescription = "主菜单")
                            }
                        },
                        actions = {
                            // 搜索图标放在"重新扫描"左边：按书名或标签筛选。
                            IconButton(onClick = {
                                val nextOpen = !comicSearchOpen
                                comicSearchOpen = nextOpen
                                if (nextOpen) {
                                    queryInput = query
                                } else {
                                    query = ""
                                    queryInput = ""
                                    keyboard?.hide()
                                }
                            }) {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription = "搜索书名或标签",
                                    tint = if (comicSearchOpen || query.isNotEmpty()) {
                                        Color(0xFFFFE082)
                                    } else {
                                        Color.White
                                    }
                                )
                            }
                            TextButton(
                                onClick = { scanToken++ },
                                colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                            ) { Text("重新扫描") }
                        }
                    )
                    }
                }

            ) { padding ->
                if (folderUri == null) {
                    Box(
                        Modifier.fillMaxSize().padding(padding).padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("选择一个包含多个 ZIP 漫画的文件夹", style = MaterialTheme.typography.bodyLarge)
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = { pickFolder() }, shape = RectangleShape) { Text("选择漫画文件夹") }
                        }
                    }
                } else {
                    Box(
                            Modifier
                                .fillMaxSize()
                                // 网格本身铺满整屏；木纹由卡片携带并随内容滚动，这里只做同色兜底。
                                .background(ShelfWood)
                        ) {
                        val density = LocalDensity.current
                        val statusBarDp = with(density) {
                            WindowInsets.statusBars.getTop(density).toDp()
                        }
                        val navBarDp = with(density) {
                            WindowInsets.navigationBars.getBottom(density).toDp()
                        }
                        val fixedTopBarDp = 64.dp
                        // 顶栏高度按实际测量值算（含状态栏），不再自己按 64dp + 状态栏估：
                        // 估小了标签条就会压到第一排封面上。
                        var tagsHeightPx by remember { mutableIntStateOf(0) }
                        val appBarDp = if (appBarHeightPx > 0) {
                            with(density) { appBarHeightPx.toDp() }
                        } else {
                            statusBarDp + fixedTopBarDp
                        }
                        val headerHeightDp = appBarDp + with(density) { tagsHeightPx.toDp() }
                        // 头部高度是量出来的：第一帧只有估的高度，第二帧才是真实高度。
                        // LazyGrid 遇到 contentPadding 变大会把当前第一个可见项钉在原地，
                        // 结果第一排就被顶到标签条底下去了。所以高度一变、列表还在顶部时，
                        // 把网格滚回 0 偏移，第一排正好落在头部下方。
                        LaunchedEffect(headerHeightDp) {
                            // 等这一帧的重排（含 LazyGrid 对 contentPadding 变化的锚定补偿）落地，
                            // 再把顶部偏移清掉，否则第一排还会停在标签条底下。
                            withFrameNanos { }
                            withFrameNanos { }
                            if (comicGridState.firstVisibleItemIndex == 0 &&
                                comicGridState.firstVisibleItemScrollOffset != 0
                            ) {
                                comicGridState.scrollToItem(0, 0)
                            }
                            if (comicLandscapeGridState.firstVisibleItemIndex == 0 &&
                                comicLandscapeGridState.firstVisibleItemScrollOffset != 0
                            ) {
                                comicLandscapeGridState.scrollToItem(0, 0)
                            }
                        }
                        // 头部可见高度不再在组合里读 offsetPx：那个值每滚动一像素就变，
                        // 在这里读会让整个书架（含网格和所有卡片）每帧重组，滑起来发卡。
                        // 需要跟随头部的地方统一用 layout 阶段读取的偏移，只重排、不重组。
                        SideEffect {
                            val totalHeaderPx = appBarHeightPx + tagsHeightPx
                            headerScroll.heightPx = totalHeaderPx
                            headerScroll.offsetPx = headerScroll.offsetPx
                                .coerceIn(-totalHeaderPx.toFloat(), 0f)
                        }
                        if (comics.isNotEmpty()) {
                            var tagsExpanded by rememberSaveable { mutableStateOf(false) }
                            Column(
                                Modifier
                                    .align(Alignment.TopCenter)
                                    .zIndex(2f)
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        translationY = headerScroll.offsetPx
                                    }
                                    .padding(top = appBarDp)
                                    .onSizeChanged { size ->
                                        if (size.height > 0) tagsHeightPx = size.height
                                    }
                                    .clipToBounds()
                                    .background(Color.White)
                                    .padding(horizontal = 16.dp, vertical = 4.dp)
                            ) {
                                FlowRow(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FilterChip(
                                        selected = selectedTags.isEmpty(),
                                        onClick = { selectedTags = emptySet() },
                                        label = { Text(ALL_TAGS) }, shape = RectangleShape
                                    )
                                    // 默认只露前 3 个标签，其余收进「更多」里，避免标签多时占满整行。
                                    val shownTags = if (tagsExpanded) allTags else allTags.take(3)
                                    shownTags.forEach { tag ->
                                        val selected = tag in selectedTags
                                        FilterChip(
                                            selected = selected,
                                            onClick = {
                                                selectedTags = if (selected) selectedTags - tag else selectedTags + tag
                                            },
                                            label = { Text(tag) }, shape = RectangleShape
                                        )
                                    }
                                    if (allTags.size > 3) {
                                        AssistChip(
                                            onClick = { tagsExpanded = !tagsExpanded },
                                            label = {
                                                Text(if (tagsExpanded) "收起" else "更多 ${allTags.size - 3}")
                                            },
                                            trailingIcon = {
                                                Icon(
                                                    if (tagsExpanded) Icons.Default.KeyboardArrowUp
                                                    else Icons.Default.KeyboardArrowDown,
                                                    contentDescription = if (tagsExpanded) "收起标签" else "展开其余标签"
                                                )
                                            },
                                            shape = RectangleShape
                                        )
                                    }
                                    AssistChip(
                                        onClick = resetComicFilters,
                                        label = { Text("重置") },
                                        shape = RectangleShape
                                    )
                                }
                                if (comicSearchOpen) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(top = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedTextField(
                                            value = queryInput,
                                            onValueChange = { queryInput = it },
                                            modifier = Modifier.weight(1f),
                                            singleLine = true,
                                            placeholder = { Text("搜索书名、作者或标签") },
                                            trailingIcon = {
                                                if (queryInput.isNotEmpty()) {
                                                    TextButton(onClick = {
                                                        queryInput = ""
                                                        query = ""
                                                    }) { Text("清除") }
                                                }
                                            },
                                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                            keyboardActions = KeyboardActions(onSearch = {
                                                query = queryInput.trim()
                                                keyboard?.hide()
                                            })
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Button(
                                            onClick = {
                                                query = queryInput.trim()
                                                keyboard?.hide()
                                            },
                                            shape = RectangleShape
                                        ) { Text("搜索") }
                                    }
                                }
                            }
                        }

                        if (loading) {
                            Column(
                                Modifier
                                    .align(Alignment.TopCenter)
                                    .zIndex(3f)
                                    .fillMaxWidth()
                                    .offset { IntOffset(0, headerScroll.visibleHeightPx.roundToInt()) }
                            ) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(
                                    "正在扫描漫画…",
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
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .zIndex(3f)
                                    .padding(start = 16.dp, end = 16.dp)
                                    .offset {
                                        IntOffset(
                                            0,
                                            headerScroll.visibleHeightPx.roundToInt() + 8.dp.roundToPx()
                                        )
                                    }
                            )
                        }

                        val emptyText = when {
                            loading -> null
                            comics.isEmpty() -> null
                            visibleGroups.isEmpty() -> "没有匹配的漫画。"
                            else -> null
                        }
                        if (emptyText != null) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(emptyText, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } else {
                            BoxWithConstraints(
                                Modifier
                                    .fillMaxSize()
                                    .nestedScroll(headerScroll.connection)
                            ) {
                                val portrait = maxWidth < maxHeight
                                // 向下滚时新卡片一进来就要现解封面，会顿一下；这里提前把下面十几本解好，
                                // 让下划和上划一样顺。已经在 IO 线程、并且按 coverSemaphore 限流。
                                val activeGridState = if (portrait) comicGridState else comicLandscapeGridState
                                LaunchedEffect(activeGridState, visibleGroups) {
                                    if (visibleGroups.isEmpty()) return@LaunchedEffect
                                    snapshotFlow { activeGridState.firstVisibleItemIndex }
                                        .collectLatest { first ->
                                            val start = (first - 2).coerceAtLeast(0)
                                            val end = (first + 12).coerceAtMost(visibleGroups.lastIndex)
                                            withContext(Dispatchers.IO) {
                                                for (index in start..end) {
                                                    val comic = visibleGroups.getOrNull(index)?.first ?: continue
                                                    runCatching { ensureCover(context, comic) }
                                                }
                                            }
                                        }
                                }
                                // 封面尺寸按头部完整展开时计算；折叠时不重新缩放卡片，避免滚动中跳动。
                                val shelfHeight = maxHeight - headerHeightDp - navBarDp
                                val portraitColumns = 4
                                val landscapeColumns = 5
                                if (portrait) {
                                    // 竖屏按用户要求一行 4 个；横屏保持原来的 5 列密度。
                                    val columns = portraitColumns
                                    val fillerCount = (columns - visibleGroups.size % columns) % columns
                                    val cellWidth = maxWidth / columns
                                    val cover = cellWidth - 16.dp
                                    val maxCover = DpSize(cover, cover / 0.72f)
                                    val gridHeight = maxHeight + headerHeightDp
                                    // requiredHeight 在子项超出父约束时会把内容垂直居中（把网格顶到屏幕外），
                                    // 这里用 wrapContentHeight(Top, unbounded) 保证网格顶对齐在屏幕 y=0，
                                    // 第一排正好落在头部下方。
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .wrapContentHeight(align = Alignment.Top, unbounded = true)
                                            .offset { IntOffset(0, headerScroll.offsetPx.roundToInt()) }
                                    ) {
                                    LazyVerticalGrid(
                                        state = comicGridState,
                                        columns = GridCells.Fixed(columns),
                                        // 顶部留出整块头部的高度，头部折叠多少就把网格整体上移多少（只做绘制位移）。
                                        // contentPadding 保持常量，滚动时不会再触发整块网格重排，滑动更顺。
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(gridHeight),
                                        verticalArrangement = Arrangement.spacedBy(0.dp),
                                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                                        contentPadding = PaddingValues(top = headerHeightDp, bottom = navBarDp)
                                    ) {
                                        items(visibleGroups, key = { it.key }) { group ->
                                            if (group.isCollection) {
                                                ComicGroupCard(
                                                    group = group,
                                                    maxCover = maxCover,
                                                    onOpen = { collectionKey = group.key }
                                                )
                                            } else {
                                                val comic = group.first
                                                ComicCard(
                                                    comic = comic,
                                                    cover = thumbFile(context, comic),
                                                    maxCover = maxCover,
                                                    onOpen = { detailUri = comic.uri.toString() }
                                                )
                                            }
                                        }
                                        // 最后一行不足 5 个时，用同款木纹空格补齐，隔板连成整层。
                                        items(fillerCount) { EmptyShelfCell(maxCover) }
                                    }
                                    }
                                } else {
                                    // 横屏：一行 5 个；按锁定的书架高度反推封面，一屏正好两行，封面尽量放大。
                                    val columns = landscapeColumns
                                    val fillerCount = (columns - visibleGroups.size % columns) % columns
                                    val plankH = 52.dp
                                    val topGap = 12.dp
                                    val rowBudget = shelfHeight / 2
                                    var coverH = rowBudget - plankH - topGap
                                    var coverW = coverH * 0.72f
                                    val cellW = maxWidth / columns
                                    val maxW = cellW - 18.dp
                                    if (coverW > maxW) {
                                        coverW = maxW
                                        coverH = coverW / 0.72f
                                    }
                                    val maxCover = DpSize(coverW, coverH)
                                    val gridHeight = maxHeight + headerHeightDp
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .wrapContentHeight(align = Alignment.Top, unbounded = true)
                                            .offset { IntOffset(0, headerScroll.offsetPx.roundToInt()) }
                                    ) {
                                    LazyVerticalGrid(
                                        state = comicLandscapeGridState,
                                        columns = GridCells.Fixed(columns),
                                        // 横屏同理：常量内边距 + 绘制位移跟随头部折叠，滚动时不重排网格。
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(gridHeight),
                                        verticalArrangement = Arrangement.spacedBy(0.dp),
                                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                                        contentPadding = PaddingValues(top = headerHeightDp, bottom = navBarDp)
                                    ) {
                                        items(visibleGroups, key = { it.key }) { group ->
                                            if (group.isCollection) {
                                                ComicGroupCard(
                                                    group = group,
                                                    maxCover = maxCover,
                                                    onOpen = { collectionKey = group.key }
                                                )
                                            } else {
                                                val comic = group.first
                                                ComicCard(
                                                    comic = comic,
                                                    cover = thumbFile(context, comic),
                                                    maxCover = maxCover,
                                                    onOpen = { detailUri = comic.uri.toString() }
                                                )
                                            }
                                        }
                                        items(fillerCount) { EmptyShelfCell(maxCover) }
                                    }
                                    }
                                }
                            }
                        }
                        // 底部系统导航预留区直接画成书架蓝，避免任何浅色底露出白边。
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
    }

        // 离开音乐页时，右下角显示悬浮播放器（小方块 → 展开为暂停/叉号）。
        if (musicPlayback.track != null &&
            (showSettingsScreen || section != ShelfSection.MUSIC)
        ) {
            MusicFloatingPlayer(
                playback = musicPlayback,
                expanded = musicExpanded,
                onExpand = { musicExpanded = true },
                onCollapse = { musicExpanded = false },
                modifier = Modifier.align(Alignment.BottomEnd).padding(24.dp)
            )
        }

        MainMenuOverlay(
            open = menuOpen,
            showSettings = showSettingsScreen,
            section = section,
            onClose = { menuOpen = false },
            onSelectSection = { selected ->
                sectionName = selected.name
                showSettingsScreen = false
                menuOpen = false
            },
            onOpenSettings = {
                showSettingsScreen = true
                menuOpen = false
            }
        )
    }
}

@Composable
private fun MainMenuOverlay(
    open: Boolean,
    showSettings: Boolean,
    section: ShelfSection,
    onClose: () -> Unit,
    onSelectSection: (ShelfSection) -> Unit,
    onOpenSettings: () -> Unit
) {
    if (!open) return
    Box(
        Modifier
            .fillMaxSize()
            .zIndex(10f)
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClose
            )
    ) {
        Surface(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .fillMaxHeight()
                .width(300.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 8.dp
        ) {
            Column(Modifier.fillMaxSize()) {
                // 顶部标题栏和详情页保持一致：同样的蓝底、同样 64dp 的高度，位置与详情页标题栏平齐。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .background(ShelfBarBlue)
                        .height(64.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        "主菜单",
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleLarge
                    )
                }
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 8.dp)
                ) {
                    ShelfSection.entries.forEach { entry ->
                        MenuRow(
                            text = entry.title,
                            selected = !showSettings && section == entry
                        ) { onSelectSection(entry) }
                    }
                    HorizontalDivider()
                    MenuRow("设置", showSettings, onOpenSettings)
                }
            }
        }
    }
}

/** 显示文件夹路径的最后一段，便于在设置页确认当前选择。 */
private fun folderLabel(uri: Uri?): String {
    if (uri == null) return "未选择"
    val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: uri.toString()
    return id.substringAfter(':', id).ifBlank { id }
}

@Composable
private fun FolderDialogRow(title: String, current: String, onPick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                current,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        TextButton(onClick = onPick) { Text("选择") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShelfSettingsContent(
    prefs: android.content.SharedPreferences,
    generalOrientation: String,
    onGeneralOrientationChange: (String) -> Unit,
    comicFolderUri: Uri?,
    videoFolderUri: Uri?,
    animeFolderUri: Uri?,
    novelFolderUri: Uri?,
    musicFolderUri: Uri?,
    audiobookFolderUri: Uri?,
    asmrFolderUri: Uri?,
    onPickComicFolder: () -> Unit,
    onPickVideoFolder: () -> Unit,
    onPickAnimeFolder: () -> Unit,
    onPickNovelFolder: () -> Unit,
    onPickMusicFolder: () -> Unit,
    onPickAudiobookFolder: () -> Unit,
    onPickAsmrFolder: () -> Unit,
    modifier: Modifier = Modifier
) {
    var tab by rememberSaveable { mutableStateOf("general") }
    val module = runCatching { ShelfSection.valueOf(tab) }.getOrNull()

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = tab == "general",
                onClick = { tab = "general" },
                label = { Text("通用") },
                shape = RectangleShape
            )
            ShelfSection.entries.forEach { item ->
                FilterChip(
                    selected = module == item,
                    onClick = { tab = item.name },
                    label = { Text(item.title) }, shape = RectangleShape
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        when (module) {
            ShelfSection.COMIC -> ComicSettings(prefs)
            ShelfSection.ANIME -> VideoSettings(prefs)
            ShelfSection.VIDEO -> VideoSettings(prefs)
            ShelfSection.NOVEL -> NovelSettings(prefs)
            ShelfSection.MUSIC -> MusicSettings(prefs)
            ShelfSection.AUDIOBOOK -> MusicSettings(prefs)
            ShelfSection.ASMR -> MusicSettings(prefs)
            null -> GeneralSettings(
                orientationMode = generalOrientation,
                onOrientationChange = onGeneralOrientationChange,
                comicFolderUri = comicFolderUri,
                videoFolderUri = videoFolderUri,
                animeFolderUri = animeFolderUri,
                novelFolderUri = novelFolderUri,
                musicFolderUri = musicFolderUri,
                audiobookFolderUri = audiobookFolderUri,
                asmrFolderUri = asmrFolderUri,
                onPickComicFolder = onPickComicFolder,
                onPickVideoFolder = onPickVideoFolder,
                onPickAnimeFolder = onPickAnimeFolder,
                onPickNovelFolder = onPickNovelFolder,
                onPickMusicFolder = onPickMusicFolder,
                onPickAudiobookFolder = onPickAudiobookFolder,
                onPickAsmrFolder = onPickAsmrFolder
            )
        }
    }
}

@Composable
private fun GeneralSettings(
    orientationMode: String,
    onOrientationChange: (String) -> Unit,
    comicFolderUri: Uri?,
    videoFolderUri: Uri?,
    animeFolderUri: Uri?,
    novelFolderUri: Uri?,
    musicFolderUri: Uri?,
    audiobookFolderUri: Uri?,
    asmrFolderUri: Uri?,
    onPickComicFolder: () -> Unit,
    onPickVideoFolder: () -> Unit,
    onPickAnimeFolder: () -> Unit,
    onPickNovelFolder: () -> Unit,
    onPickMusicFolder: () -> Unit,
    onPickAudiobookFolder: () -> Unit,
    onPickAsmrFolder: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("通用", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
        Text("屏幕方向", style = MaterialTheme.typography.titleSmall)
        SettingsOption("跟随系统", orientationMode == "system") { onOrientationChange("system") }
        SettingsOption("竖屏", orientationMode == "portrait") { onOrientationChange("portrait") }
        SettingsOption("横屏", orientationMode == "landscape") { onOrientationChange("landscape") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        Text("媒体文件夹", style = MaterialTheme.typography.titleSmall)
        FolderDialogRow("漫画", folderLabel(comicFolderUri), onPickComicFolder)
        FolderDialogRow("动漫", folderLabel(animeFolderUri), onPickAnimeFolder)
        FolderDialogRow("AV", folderLabel(videoFolderUri), onPickVideoFolder)
        FolderDialogRow("小说", folderLabel(novelFolderUri), onPickNovelFolder)
        FolderDialogRow("音乐", folderLabel(musicFolderUri), onPickMusicFolder)
        FolderDialogRow("有声书", folderLabel(audiobookFolderUri), onPickAudiobookFolder)
        FolderDialogRow("ASMR", folderLabel(asmrFolderUri), onPickAsmrFolder)

        Spacer(Modifier.height(8.dp))
        Text(
            "切换文件夹后会自动扫描对应模块；漫画、小说和视频的独立阅读/播放方向仍可在各自设置中调整。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ComicSettings(prefs: android.content.SharedPreferences) {
    var orientationMode by remember { mutableStateOf(prefs.getString("reader_orientation", "portrait") ?: "portrait") }
    var scaleMode by remember { mutableStateOf(prefs.getString("reader_scale_mode", "fit") ?: "fit") }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("漫画观看页", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))

        Text("屏幕方向", style = MaterialTheme.typography.titleSmall)
        SettingsOption("竖屏", orientationMode == "portrait") {
            orientationMode = "portrait"
            prefs.edit().putString("reader_orientation", "portrait").apply()
        }
        SettingsOption("横屏", orientationMode == "landscape") {
            orientationMode = "landscape"
            prefs.edit().putString("reader_orientation", "landscape").apply()
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        Text("缩放方式", style = MaterialTheme.typography.titleSmall)
        SettingsOption("符合屏幕", scaleMode == "fit") {
            scaleMode = "fit"
            prefs.edit().putString("reader_scale_mode", "fit").apply()
        }
        SettingsOption("符合宽度", scaleMode == "width") {
            scaleMode = "width"
            prefs.edit().putString("reader_scale_mode", "width").apply()
        }
        SettingsOption("符合高度", scaleMode == "height") {
            scaleMode = "height"
            prefs.edit().putString("reader_scale_mode", "height").apply()
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "说明：这里只设置漫画观看页的默认方向和缩放方式；应用其他页面跟随系统横竖屏。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun VideoSettings(prefs: android.content.SharedPreferences) {
    var orientationMode by remember { mutableStateOf(prefs.getString("video_orientation", "system") ?: "system") }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("视频播放页", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))

        Text("屏幕方向", style = MaterialTheme.typography.titleSmall)
        SettingsOption("跟随系统", orientationMode == "system") {
            orientationMode = "system"
            prefs.edit().putString("video_orientation", "system").apply()
        }
        SettingsOption("竖屏", orientationMode == "portrait") {
            orientationMode = "portrait"
            prefs.edit().putString("video_orientation", "portrait").apply()
        }
        SettingsOption("横屏", orientationMode == "landscape") {
            orientationMode = "landscape"
            prefs.edit().putString("video_orientation", "landscape").apply()
        }
    }
}

@Composable
private fun NovelSettings(prefs: android.content.SharedPreferences) {
    // 默认 22sp（用 _v2 键，避免旧设备里存着的 18sp 把新默认值顶掉）。
    var fontSize by remember {
        mutableStateOf(
            if (prefs.contains("novel_font_size_v2")) prefs.getFloat("novel_font_size_v2", 22f)
            else prefs.getFloat("novel_font_size", 22f)
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("小说阅读页", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))

        Text("字号", style = MaterialTheme.typography.titleSmall)
        SettingsOption("小", fontSize <= 17f) {
            fontSize = 18f
            prefs.edit().putFloat("novel_font_size_v2", 18f).apply()
        }
        SettingsOption("标准（默认）", fontSize > 17f && fontSize < 21f) {
            fontSize = 22f
            prefs.edit().putFloat("novel_font_size_v2", 22f).apply()
        }
        SettingsOption("大", fontSize >= 21f) {
            fontSize = 26f
            prefs.edit().putFloat("novel_font_size_v2", 26f).apply()
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "说明：阅读页里也可以随时用 A- / A+ 调整字号。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun MusicSettings(prefs: android.content.SharedPreferences) {
    var backgroundPlay by remember { mutableStateOf(prefs.getBoolean("music_background_play", true)) }
    var autoNext by remember { mutableStateOf(prefs.getBoolean("music_auto_next", true)) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("音乐播放", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))

        SettingsSwitch("后台播放", backgroundPlay) {
            backgroundPlay = it
            prefs.edit().putBoolean("music_background_play", it).apply()
        }
        SettingsSwitch("自动播放下一首", autoNext) {
            autoNext = it
            prefs.edit().putBoolean("music_auto_next", it).apply()
        }
    }
}

@Composable
private fun SettingsSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Switch(checked = checked, onCheckedChange = onChange)
        Spacer(Modifier.width(12.dp))
        Text(label)
    }
}

@Composable
private fun SettingsOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

/**
 * 空格子：最后一行不满 5 个时补齐。只保留木纹背板和隔板，不显示封面与标题，
 * 让整层木书架在左右和底部都连续铺满。
 */
@Composable
internal fun EmptyShelfCell(maxCover: DpSize) {
    // 用小尺寸木纹贴图做卡片背板：原图 2560px 缩到一格里做采样太重，滑动会发卡。
    val smallWood = painterResource(R.drawable.shelf_wood_small)
    val coverWidth = minOf(maxCover.width, maxCover.height * 0.72f)
    val coverHeight = coverWidth / 0.72f
    Column(
        Modifier
            .fillMaxWidth()
            .drawBehind { with(smallWood) { draw(size) } }
            .padding(top = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.width(coverWidth).height(coverHeight))
        ShelfPlank(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {}
    }
}
@Composable
internal fun ComicCard(
    comic: Comic,
    cover: File,
    maxCover: DpSize,
    onOpen: () -> Unit
) {
    val context = LocalContext.current
    val smallWood = painterResource(R.drawable.shelf_wood_small)
    val srcCover = remember(comic.key) { coverFile(context, comic) }
    // 书架只显示小缩略图；缩略图还没生成好时先显示空态，不在主线程 stat 文件。
    var coverModel by remember(comic.key) { mutableStateOf<File?>(null) }
    // 不在主线程读 .count 小文件；统一交给下面的 IO 探测，避免快速滑动时卡顿。
    var pageCount by remember(comic.key) { mutableStateOf<Int?>(null) }

    // 封面与缩略图按需生成：只有卡片真正显示时才读 ZIP，避免首次扫描复制整库文件。
    LaunchedEffect(comic.key) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                // cover 传入的就是缩略图文件；缺失时 ensureCover 会先出原封面再压小图。
                if (!cover.isFile || !srcCover.isFile) ensureCover(context, comic)
                if (pageCount == null) probeComic(context, comic) else null
            }
        }
        coverModel = when {
            cover.isFile && cover.length() > 0L -> cover
            srcCover.isFile && srcCover.length() > 0L -> srcCover
            else -> null
        }
        result.getOrNull()?.let { if (pageCount == null) pageCount = it }
    }

    val coverWidth = minOf(maxCover.width, maxCover.height * 0.72f)
    val coverHeight = coverWidth / 0.72f
    // 请求只建一次：避免每次重组都在主线程 stat 文件、重新拼缓存键。
    val coverRequest = remember(coverModel) {
        coverModel?.let { file ->
            ImageRequest.Builder(context)
                .data(file)
                .memoryCacheKey("${file.absolutePath}:${file.lastModified()}")
                .build()
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            // 背板木纹画在卡片自身上，随网格一起滚动，而不是固定在屏幕上。
            .drawBehind { with(smallWood) { draw(size) } }
            .padding(top = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .width(coverWidth)
                .height(coverHeight)
                .shadow(7.dp, RectangleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "ZIP",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (coverRequest != null) {
                AsyncImage(
                    model = coverRequest,
                    contentDescription = comic.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            }
            pageCount?.let { count ->
                Surface(
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                    color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.82f),
                    shape = RectangleShape
                ) {
                    Text(
                        "${count}P",
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.inverseOnSurface
                    )
                }
            }
        }
        // 名称印在木隔板上：隔板本身就在卡片里，会跟着内容一起滚动。
        ShelfPlank(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(
                comic.name,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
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

/**
 * 合集卡片：一个主封面，右侧露出其他 3 部的封面边。
 * 点进入合集列表，再点某一部进入该部的详情页。
 */
@Composable
private fun ComicGroupCard(
    group: ComicGroup,
    maxCover: DpSize,
    onOpen: () -> Unit
) {
    val context = LocalContext.current
    val smallWood = painterResource(R.drawable.shelf_wood_small)
    val members = remember(group.key) { group.comics.take(4) }
    // 书架只显示小缩略图；缩略图缺失时回退到原封面。
    var files by remember(group.key) { mutableStateOf<List<File>>(emptyList()) }
    var ready by remember(group.key) { mutableStateOf(false) }

    LaunchedEffect(group.key) {
        val result = withContext(Dispatchers.IO) {
            members.forEach { runCatching { ensureCover(context, it) } }
            members.map { member ->
                thumbFile(context, member).takeIf { it.isFile && it.length() > 0L }
                    ?: coverFile(context, member)
            }
        }
        files = result
        ready = true
    }

    val coverWidth = minOf(maxCover.width, maxCover.height * 0.72f)
    val coverHeight = coverWidth / 0.72f
    val peek = 5.dp
    // 最多露出 3 部，主封面相应变窄，给右侧的封面边留出位置。
    val backCount = (members.size - 1).coerceAtLeast(0)
    val mainWidth = coverWidth - peek * backCount

    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            // 背板木纹画在卡片自身上，随网格一起滚动，而不是固定在屏幕上。
            .drawBehind { with(smallWood) { draw(size) } }
            .padding(top = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
            Box(Modifier.width(coverWidth).height(coverHeight).shadow(7.dp, RectangleShape)) {
                // 从最靠右的一部画起，依次被前面的封面压住，只在右侧露出一条边。
                for (index in backCount downTo 1) {
                    val file = files.getOrNull(index)
                    Box(
                        Modifier
                            .width(mainWidth + peek * index)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        if (ready && file != null && file.isFile) {
                            AsyncImage(
                                model = ImageRequest.Builder(context).data(file)
                                    .memoryCacheKey("${file.absolutePath}:${file.lastModified()}")
                                    .build(),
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
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "ZIP",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val main = files.getOrNull(0)
                    if (ready && main != null && main.isFile) {
                        AsyncImage(
                            model = ImageRequest.Builder(context).data(main)
                                .memoryCacheKey("${main.absolutePath}:${main.lastModified()}")
                                .build(),
                            contentDescription = group.name,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                    }
                }
                Surface(
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                    color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.82f),
                    shape = RectangleShape
                ) {
                    Text(
                        "${group.comics.size}部",
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.inverseOnSurface
                    )
                }
            }

        // 合集名同样印在木隔板上。
        ShelfPlank(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(
                group.name,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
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

/**
 * 在卡片底部画一条木隔板：亮面 + 主体 + 底部阴影，模拟书架层板。
 * 画在每张卡片里，宽度铺满卡片，相邻卡片拼起来就是一整层。
 */
@Composable
internal fun ShelfPlank(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit
) {
    val texture = painterResource(R.drawable.shelf_wood_small)
    Box(modifier.drawBehind { drawPlankEdges() }, contentAlignment = Alignment.Center) {
        Image(
            painter = texture,
            contentDescription = null,
            modifier = Modifier.matchParentSize(),
            contentScale = ContentScale.Crop
        )
        // 压暗：隔板比背后的柜体深一档，层次才分得开。
        val scrim = remember {
            Brush.verticalGradient(
                listOf(Color(0x55000000), Color(0x40200F02), Color(0x70000000))
            )
        }
        Box(
            Modifier
                .matchParentSize()
                .background(scrim)
        )
        content()
    }
}

/** 隔板上沿高光、下沿暗线，做出层板的厚度。 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPlankEdges() {
    drawRect(
        color = Color(0x55FFFFFF),
        topLeft = Offset(0f, 0f),
        size = Size(size.width, 1.5.dp.toPx())
    )
    drawRect(
        color = Color(0x88000000),
        topLeft = Offset(0f, size.height - 2.dp.toPx()),
        size = Size(size.width, 2.dp.toPx())
    )
}

/** 主菜单浮层里的一行。 */
@Composable
private fun MenuRow(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
            )
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium, fontSize = 18.sp)
    }
}











