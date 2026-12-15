package com.example.comicshelf

import android.app.Activity
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// 页表内存缓存：返回再进或切屏时不用重新读 ZIP 中央目录
private val pageTableCache = HashMap<String, List<ComicPage>>()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComicReaderScreen(comic: Comic, prefs: SharedPreferences, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pages by remember(comic.uri) { mutableStateOf<List<ComicPage>>(emptyList()) }
    var loading by remember(comic.uri) { mutableStateOf(true) }
    var failure by remember(comic.uri) { mutableStateOf<String?>(null) }
    var reloadToken by remember(comic.uri) { mutableStateOf(0) }
    var initialPageApplied by remember(comic.uri) { mutableStateOf(false) }
    // 进入阅读器时直接看正文，不自动弹出缩略图/控制栏。
    var showControls by remember(comic.uri) { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val orientationPrefKey = "reader_orientation"
    var orientationMode by rememberSaveable(comic.uri) {
        mutableStateOf(prefs.getString(orientationPrefKey, "portrait") ?: "portrait")
    }
    val scalePrefKey = "reader_scale_mode"
    var scaleMode by rememberSaveable(comic.uri) {
        mutableStateOf(prefs.getString(scalePrefKey, "fit") ?: "fit")
    }
    var coverMessage by remember { mutableStateOf<String?>(null) }
    // 记住每一页的宽高比，用来判断"点到的是漫画图片还是图片外的黑边"。
    val pageAspect = remember(comic.uri) { mutableStateMapOf<String, Float>() }
    val savedPage = remember(comic.uri) { prefs.getInt(progressKey(comic.uri), 0) }
    val pagerState = rememberPagerState(initialPage = 0) { pages.size }

    fun applyOrientation(mode: String) {
        val activity = context as? Activity ?: return
        activity.requestedOrientation = when (mode) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    fun saveProgress() {
        if (pages.isNotEmpty() && pagerState.currentPage <= pages.lastIndex) {
            prefs.edit().putInt(progressKey(comic.uri), pagerState.currentPage).apply()
        }
    }

    BackHandler {
        saveProgress()
        onBack()
    }

    // 阅读器是深色界面，把状态栏/导航栏改成黑色、图标切成浅色，返回书架时恢复白色。
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        window?.statusBarColor = Color.Black.toArgb()
        window?.navigationBarColor = Color.Black.toArgb()
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        onDispose {
            window?.statusBarColor = Color.White.toArgb()
            window?.navigationBarColor = Color.White.toArgb()
            controller?.isAppearanceLightStatusBars = true
            controller?.isAppearanceLightNavigationBars = true
        }
    }

    // 应用阅读方向设置；离开阅读器时恢复为未指定。
    LaunchedEffect(orientationMode) {
        applyOrientation(orientationMode)
    }
    DisposableEffect(Unit) {
        onDispose { applyOrientation("system") }
    }



    LaunchedEffect(comic.uri, reloadToken) {
        val cachedPages = pageTableCache[comic.key]
        if (cachedPages != null && cachedPages.isNotEmpty() && reloadToken == 0) {
            // 再次进入：直接用内存里的页表，立即可翻页
            pages = cachedPages
            loading = false
            failure = null
            initialPageApplied = false
            return@LaunchedEffect
        }
        loading = true
        failure = null
        initialPageApplied = false
        pages = emptyList()
        try {
            val loaded = withContext(Dispatchers.IO) {
                // 只读 ZIP 中央目录拿到页表，不解压整本漫画。
                listPages(context, comic)
            }
            pages = loaded
            if (loaded.isNotEmpty()) pageTableCache[comic.key] = loaded
            // 清理页面缓存放到后台，避免打开大漫画时被遍历缓存目录拖慢
            scope.launch(Dispatchers.IO) { runCatching { trimPageCache(context, comic.key) } }
            if (loaded.isEmpty()) {
                failure = "ZIP 中没有找到支持的图片（JPG、PNG、WEBP、BMP）。"
            }
        } catch (e: Exception) {
            failure = "无法读取 ZIP：${e.message ?: "文件可能已损坏或受密码保护"}"
        } finally {
            loading = false
        }
    }

    // 页面加载完成后再跳到上次阅读位置，避免页码越界。
    LaunchedEffect(pages) {
        if (pages.isNotEmpty() && !initialPageApplied) {
            val target = savedPage.coerceIn(0, pages.lastIndex)
            if (target > 0) {
                // 等 Pager 的 pageCount 更新后再跳转，避免旋转/重建时越界闪退
                runCatching {
                    snapshotFlow { pagerState.pageCount }.first { it > target }
                    pagerState.scrollToPage(target)
                }
            }
            initialPageApplied = true
        }
    }

    LaunchedEffect(pagerState.currentPage, pages.size, initialPageApplied) {
        if (initialPageApplied && pages.isNotEmpty() && pagerState.currentPage <= pages.lastIndex) {
            prefs.edit().putInt(progressKey(comic.uri), pagerState.currentPage).apply()
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        when {
            loading -> CircularProgressIndicator(color = Color.White, modifier = Modifier.align(Alignment.Center))
            failure != null -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.align(Alignment.Center).padding(24.dp)
            ) {
                Text(failure!!, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { reloadToken++ }, shape = RectangleShape) {
                    Text("重试", color = Color.White)
                }
            }
            pages.isNotEmpty() -> {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    beyondViewportPageCount = 1
                ) { index ->
                    val page = pages[index]
                    ReaderPage(
                        comic = comic,
                        page = page,
                        scaleMode = scaleMode,
                        onAspect = { ratio -> pageAspect[page.file.absolutePath] = ratio }
                    )
                }

                // 点击层：左侧上一页，右侧下一页；下方/中间点击切换页面控制栏（含缩略图和滑块）。
                // 不消费按下事件，避免挡住左右滑动翻页。
                // 控制栏已显示时，点击缩略图/滑块以外的页面区域会关闭控制栏。
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(pages.size, showControls, scaleMode, pageAspect.size) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var moved = false
                                var upPos = down.position
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull() ?: break
                                    upPos = change.position
                                    val dx = upPos.x - down.position.x
                                    val dy = upPos.y - down.position.y
                                    if (dx * dx + dy * dy > 64f * 64f) moved = true
                                    if (!change.pressed) {
                                        if (!moved) {
                                            val w = size.width.toFloat().coerceAtLeast(1f)
                                            val h = size.height.toFloat().coerceAtLeast(1f)
                                            val xRatio = upPos.x / w
                                            val yRatio = upPos.y / h

                                            // 算出当前页图片真正画在哪块区域（Fit/FillWidth/FillHeight 都是居中的）。
                                            val aspect = pages.getOrNull(pagerState.currentPage)
                                                ?.let { pageAspect[it.file.absolutePath] } ?: 0f
                                            var imgW = w
                                            var imgH = h
                                            if (aspect > 0f) {
                                                when (scaleMode) {
                                                    "width" -> imgH = w / aspect
                                                    "height" -> imgW = h * aspect
                                                    else -> {
                                                        if (h * aspect <= w) imgW = h * aspect else imgH = w / aspect
                                                    }
                                                }
                                            }
                                            val left = (w - imgW) / 2f
                                            val top = (h - imgH) / 2f
                                            val onImage = aspect > 0f &&
                                                upPos.x >= left && upPos.x <= left + imgW &&
                                                upPos.y >= top && upPos.y <= top + imgH

                                            if (showControls) {
                                                // 控制栏已显示：点哪里都只是收起，不会误触翻页。
                                                showControls = false
                                            } else if (onImage) {
                                                // 点在漫画图片上：只负责调出控制栏，不翻页、不弹设置。
                                                showControls = true
                                            } else if (yRatio > 0.75f) {
                                                showControls = true
                                            } else if (xRatio < 0.34f) {
                                                val prev = (pagerState.currentPage - 1).coerceAtLeast(0)
                                                if (prev != pagerState.currentPage) scope.launch { pagerState.animateScrollToPage(prev) }
                                            } else if (xRatio > 0.66f) {
                                                if (pages.isNotEmpty()) {
                                                    val next = (pagerState.currentPage + 1)
                                                        .coerceAtMost(pages.lastIndex)
                                                    if (next != pagerState.currentPage) {
                                                        scope.launch { pagerState.animateScrollToPage(next) }
                                                    }
                                                }
                                            } else {
                                                // 黑边中间区域：调出控制栏（缩放/方向等设置从顶栏"设置"进）。
                                                showControls = true
                                            }
                                        }
                                        break
                                    }
                                }
                            }
                        }
                )

                AnimatedVisibility(
                    visible = showControls,
                    enter = fadeIn() + slideInVertically { -it / 2 },
                    exit = fadeOut() + slideOutVertically { -it / 2 },
                    modifier = Modifier.align(Alignment.TopCenter)
                ) {
                    TopAppBar(
                        title = {
                            // 长按可选中、复制文件名（用系统/输入法的选择菜单）。
                            SelectionContainer {
                                Text(comic.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        },
                        navigationIcon = {
                            TextButton(
                                onClick = {
                                    saveProgress()
                                    onBack()
                                },
                                colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                            ) { Text("返回") }
                        },
                        actions = {
                            Text(
                                "${pagerState.currentPage + 1}/${pages.size}",
                                color = Color.White,
                                modifier = Modifier.padding(end = 8.dp)
                            )
                            // 设置入口放在顶栏，避免"点屏幕中间"这种容易误触的手势。
                            TextButton(
                                onClick = { showSettings = true },
                                colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                            ) { Text("设置") }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = Color.Black.copy(alpha = 0.78f),
                            titleContentColor = Color.White
                        )
                    )
                }

                AnimatedVisibility(
                    visible = showControls && pages.isNotEmpty(),
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                    modifier = Modifier.align(Alignment.BottomCenter)
                ) {
                    BottomPageBar(
                        comic = comic,
                        pages = pages,
                        currentPage = pagerState.currentPage,
                        onPageSelected = { target ->
                            if (pages.isNotEmpty()) {
                                scope.launch {
                                    pagerState.scrollToPage(target.coerceIn(0, pages.lastIndex))
                                }
                            }
                        }
                    )
                }

                if (showSettings) {
                    AlertDialog(
                        onDismissRequest = { showSettings = false },
                        title = { Text("阅读设置", fontSize = 20.sp, fontWeight = FontWeight.Bold) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("屏幕方向", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                OrientationOption("竖屏", orientationMode == "portrait") {
                                    orientationMode = "portrait"
                                    prefs.edit().putString(orientationPrefKey, "portrait").apply()
                                }
                                OrientationOption("横屏", orientationMode == "landscape") {
                                    orientationMode = "landscape"
                                    prefs.edit().putString(orientationPrefKey, "landscape").apply()
                                }

                                Spacer(Modifier.height(6.dp))
                                Text("缩放方式", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                OrientationOption("符合屏幕", scaleMode == "fit") {
                                    scaleMode = "fit"
                                    prefs.edit().putString(scalePrefKey, "fit").apply()
                                }
                                OrientationOption("符合宽度", scaleMode == "width") {
                                    scaleMode = "width"
                                    prefs.edit().putString(scalePrefKey, "width").apply()
                                }
                                OrientationOption("符合高度", scaleMode == "height") {
                                    scaleMode = "height"
                                    prefs.edit().putString(scalePrefKey, "height").apply()
                                }

                                Spacer(Modifier.height(6.dp))
                                OutlinedButton(
                                    onClick = {
                                        val page = pages.getOrNull(pagerState.currentPage)
                                        val ok = page != null && runCatching { setComicCover(context, comic, page) }.getOrDefault(false)
                                        coverMessage = if (ok) "已将当前页设为封面" else "设置封面失败，请先翻到已加载的页面"
                                        showSettings = false
                                    },
                                    shape = RectangleShape,
                                    modifier = Modifier.fillMaxWidth().height(48.dp)
                                ) {
                                    Text("设置当前页面为封面", fontSize = 15.sp)
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showSettings = false }) {
                                Text("完成", fontSize = 16.sp)
                            }
                        }
                    )
                }

                coverMessage?.let { message ->
                    AlertDialog(
                        onDismissRequest = { coverMessage = null },
                        text = { Text(message) },
                        confirmButton = {
                            TextButton(onClick = { coverMessage = null }) { Text("知道了") }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun BottomPageBar(
    comic: Comic,
    pages: List<ComicPage>,
    currentPage: Int,
    onPageSelected: (Int) -> Unit
) {
    var sliderValue by remember { mutableFloatStateOf(currentPage.toFloat()) }
    var sliding by remember { mutableStateOf(false) }
    val thumbListState = rememberLazyListState()
    val lastIndex = pages.lastIndex.coerceAtLeast(0)
    val targetPage = if (sliding) {
        sliderValue.roundToInt().coerceIn(0, lastIndex)
    } else {
        currentPage.coerceIn(0, lastIndex)
    }

    LaunchedEffect(currentPage, sliding) {
        if (!sliding) sliderValue = currentPage.toFloat()
    }

    // 拖动滑块时，缩略图列表跟随目标页；松手后才真正翻页。
    LaunchedEffect(targetPage, sliding) {
        if (pages.isNotEmpty()) {
            // 页码较多时用 scrollToItem 立即定位，避免长距离动画造成卡顿
            thumbListState.scrollToItem(targetPage.coerceIn(0, pages.lastIndex))
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.82f))
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp)
    ) {
        Text(
            "第 ${targetPage + 1} / ${pages.size} 页",
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium
        )

        // 缩略图在滑条上方：固定高度，宽度按页面比例自适应（横屏漫画会更宽）。
        val configuration = LocalConfiguration.current
        val isLandscape = configuration.screenWidthDp > configuration.screenHeightDp
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val gap = 10.dp
            val thumbHeight = if (isLandscape) 180.dp else 126.dp
            LazyRow(
                state = thumbListState,
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                itemsIndexed(pages, key = { index, page -> "${index}_${page.file.absolutePath}" }) { index, page ->
                    PageThumbnail(
                        comic = comic,
                        page = page,
                        index = index,
                        selected = index == targetPage,
                        height = thumbHeight,
                        onClick = {
                            sliderValue = index.toFloat()
                            onPageSelected(index)
                        }
                    )
                }
            }
        }

        if (pages.size > 1) {
            ThinSlider(
                value = if (sliding) sliderValue else currentPage.toFloat(),
                valueRange = 0f..(pages.lastIndex).toFloat(),
                onValueChange = {
                    sliding = true
                    sliderValue = it
                },
                onValueChangeFinished = {
                    sliding = false
                    onPageSelected(sliderValue.roundToInt())
                },
                modifier = Modifier.fillMaxWidth(),
                color = Color.White,
                thumbSize = 24.dp,
                // 贴边滑动会撞上系统返回手势，左右各让出一点。
                horizontalInset = gestureEdgeInset()
            )
        }
    }
}

@Composable
private fun PageThumbnail(
    comic: Comic,
    page: ComicPage,
    index: Int,
    selected: Boolean,
    height: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var ready by remember(page.file.absolutePath) {
        mutableStateOf(page.file.isFile && page.file.length() > 0L)
    }
    var aspectRatio by remember(page.file.absolutePath) { mutableFloatStateOf(0.72f) }
    val borderColor = if (selected) Color.White else Color.White.copy(alpha = 0.25f)

    LaunchedEffect(page.file.absolutePath, selected) {
        // 只有缩略图真正显示时才按需解压，不做一次性解压全本。
        if (!ready) {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val entry = page.entry
                    if (entry != null) extractZipPage(context, comic, entry, page.file)
                    page.file.isFile && page.file.length() > 0L
                }.getOrDefault(false)
            }
            if (ok) ready = true
        }
    }

    val thumbH = with(LocalDensity.current) { height.roundToPx() }
    val request = remember(page.file.absolutePath, ready, thumbH) {
        ImageRequest.Builder(context)
            .data(page.file)
            .size(thumbH * 3, thumbH)
            .allowRgb565(true)
            .build()
    }
    val boxWidth = height * aspectRatio

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(boxWidth)
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .height(height)
                .fillMaxWidth()
                .background(Color(0xFF2A2A2A))
                .border(width = if (selected) 2.dp else 1.dp, color = borderColor),
            contentAlignment = Alignment.Center
        ) {
            if (ready) {
                AsyncImage(
                    model = request,
                    contentDescription = page.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                    onSuccess = { state ->
                        val size = state.painter.intrinsicSize
                        if (size.width > 0f && size.height > 0f) {
                            aspectRatio = size.width / size.height
                        }
                    }
                )
            } else {
                Text(
                    "${index + 1}",
                    color = Color.White.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "${index + 1}",
            color = if (selected) Color.White else Color.White.copy(alpha = 0.7f),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1
        )
    }
}

@Composable
private fun ReaderPage(
    comic: Comic,
    page: ComicPage,
    scaleMode: String,
    onAspect: (Float) -> Unit = {}
) {
    val context = LocalContext.current
    var ready by remember(page.file.absolutePath) {
        mutableStateOf(page.file.isFile && page.file.length() > 0L)
    }
    var failed by remember(page.file.absolutePath) { mutableStateOf(false) }

    LaunchedEffect(page.file.absolutePath) {
        if (!ready && !failed) {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val entry = page.entry
                    if (entry != null) extractZipPage(context, comic, entry, page.file)
                    page.file.isFile && page.file.length() > 0L
                }.getOrDefault(false)
            }
            if (ok) ready = true else failed = true
        }
    }

    // 漫画页通常不透明，允许 RGB_565 解码可把单页内存占用减半。
    val request = remember(page.file.absolutePath, ready) {
        ImageRequest.Builder(context)
            .data(page.file)
            .allowRgb565(true)
            .build()
    }

    val contentScale = when (scaleMode) {
        "width" -> ContentScale.FillWidth
        "height" -> ContentScale.FillHeight
        else -> ContentScale.Fit
    }
    val imageModifier = when (scaleMode) {
        "width" -> Modifier.fillMaxWidth().wrapContentHeight()
        "height" -> Modifier.fillMaxHeight().wrapContentWidth()
        else -> Modifier.fillMaxSize()
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            failed -> Text("这一页图片无法打开", color = Color.White)
            !ready -> CircularProgressIndicator(color = Color.White)
            else -> AsyncImage(
                model = request,
                contentDescription = page.name,
                modifier = imageModifier,
                contentScale = contentScale,
                onError = { failed = true },
                onSuccess = { state ->
                    val s = state.painter.intrinsicSize
                    if (s.width > 0f && s.height > 0f) onAspect(s.width / s.height)
                }
            )
        }
    }
}
@Composable
private fun OrientationOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(10.dp))
        Text(label, fontSize = 16.sp)
    }
}
