package com.example.mediahub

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
import androidx.compose.ui.graphics.graphicsLayer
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
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 页表内存缓存：返回再进或切屏时不用重新读 ZIP 中央目录。
 * 有容量上限，避免连续打开很多本多页漫画时无限保留；命中后还会确认来源仍可用。
 */
private const val PAGE_TABLE_CACHE_LIMIT = 4

/** 原始来源读不到时的提示：页数来自已保存的完整页表，不是按需缓存的若干页。 */
private const val SOURCE_LOST_NOTICE = "原始文件暂时无法读取，仅显示已缓存的页面；缺失页可重试。"

private val pageTableCache =
    object : LinkedHashMap<String, ComicPages>(PAGE_TABLE_CACHE_LIMIT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ComicPages>?): Boolean =
            size > PAGE_TABLE_CACHE_LIMIT
    }

private fun cachedPageTable(key: String): ComicPages? =
    synchronized(pageTableCache) { pageTableCache[key] }

private fun putPageTable(key: String, table: ComicPages) {
    synchronized(pageTableCache) { pageTableCache[key] = table }
}

private fun dropPageTable(key: String) {
    synchronized(pageTableCache) { pageTableCache.remove(key) }
}

/** 内存页表命中后仍要确认来源可用，避免缓存被清理后一直用一份无法恢复的页表。 */
private fun pageTableStillUsable(table: ComicPages): Boolean = when (val archive = table.archive) {
    null -> table.pages.any { it.file.isFile && it.file.length() > 0L }
    is ComicArchive.FromFile -> archive.file.isFile && archive.file.length() > 0L
    is ComicArchive.FromUri -> true
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComicReaderScreen(comic: Comic, prefs: SharedPreferences, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pages by remember(comic.uri) { mutableStateOf<List<ComicPage>>(emptyList()) }
    // 页面数据来源：原始文件随机读，或受缓存预算管理的本地 ZIP 副本。
    var archive by remember(comic.uri) { mutableStateOf<ComicArchive?>(null) }
    var loading by remember(comic.uri) { mutableStateOf(true) }
    var failure by remember(comic.uri) { mutableStateOf<String?>(null) }
    // 来源暂时读不到时用横幅提示，不遮挡已有页面的阅读。
    var notice by remember(comic.uri) { mutableStateOf<String?>(null) }
    var reloadToken by remember(comic.uri) { mutableStateOf(0) }
    var initialPageApplied by remember(comic.uri) { mutableStateOf(false) }
    // 进入阅读器时直接看正文，不自动弹出缩略图/控制栏。
    var showControls by remember(comic.uri) { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val orientationPrefKey = "reader_orientation"
    var orientationMode by rememberSaveable(comic.uri) {
        mutableStateOf(prefs.getString(orientationPrefKey, "portrait") ?: "portrait")
    }
    val flipPortraitKey = "reader_flip_portrait_v2"
    val flipLandscapeKey = "reader_flip_landscape_v2"
    var flipPortrait by rememberSaveable(comic.uri) {
        mutableStateOf(prefs.getBoolean(flipPortraitKey, false))
    }
    var flipLandscape by rememberSaveable(comic.uri) {
        mutableStateOf(prefs.getBoolean(flipLandscapeKey, false))
    }
    val scalePrefKey = "reader_scale_mode"
    var scaleMode by rememberSaveable(comic.uri) {
        mutableStateOf(prefs.getString(scalePrefKey, "fit") ?: "fit")
    }
    var coverMessage by remember { mutableStateOf<String?>(null) }
    val savedPage = remember(comic.uri) { prefs.getInt(progressKey(comic.uri), 0) }
    val pagerState = rememberPagerState(initialPage = 0) { pages.size }
    // 正在翻往的目标页：连续快速点击/滑动时以它为基准计算下一页，
    // 避免动画还没走完 currentPage 仍是旧值，导致翻页丢失或来回错乱。
    var pendingTarget by remember(comic.uri) { mutableIntStateOf(-1) }
    // 当前翻页动画任务：用户重新拖动或再次翻页时先取消上一次，避免两个动画互相抢。
    var pageAnimJob by remember(comic.uri) { mutableStateOf<Job?>(null) }
    // 拖动时的整页位移（px）。拖动只改图层平移、不驱动 Pager 滚动，
    // 这样手指移动只触发绘制、不触发排版和重组，翻页跟手、不掉帧。
    var dragOffset by remember(comic.uri) { mutableFloatStateOf(0f) }
    var dragAnimJob by remember(comic.uri) { mutableStateOf<Job?>(null) }
    fun stopDragAnimation() {
        dragAnimJob?.cancel()
        dragAnimJob = null
        dragOffset = 0f
    }
    fun stopPageAnimation() {
        pageAnimJob?.cancel()
        pageAnimJob = null
        stopDragAnimation()
        pendingTarget = -1
    }
    // 松手吸附/点击翻页都用这个：只保留一个翻页动画。
    fun animateToPage(dest: Int) {
        if (pages.isEmpty()) return
        val target = dest.coerceIn(0, pages.lastIndex)
        pendingTarget = -1
        pageAnimJob?.cancel()
        stopDragAnimation()
        pageAnimJob = scope.launch {
            try {
                pagerState.animateScrollToPage(target)
            } finally {
                if (pendingTarget == target) pendingTarget = -1
            }
        }
    }
    fun turnPage(delta: Int) {
        if (pages.isEmpty() || delta == 0) return
        val base = if (pendingTarget >= 0) pendingTarget else pagerState.currentPage
        val dest = (base + delta).coerceIn(0, pages.lastIndex)
        if (dest == base) return
        pendingTarget = dest
        pageAnimJob?.cancel()
        stopDragAnimation()
        pageAnimJob = scope.launch {
            try {
                pagerState.animateScrollToPage(dest)
            } finally {
                if (pendingTarget == dest) pendingTarget = -1
            }
        }
    }

    fun applyOrientation(mode: String) {
        val activity = context as? Activity ?: return
        // 让窗口始终跟随平板物理方向，避免小米平板把强制竖屏/横屏做成居中信箱模式；
        // 阅读内容再按用户选择的方向自行旋转，确保选竖屏就是竖屏、选横屏就是横屏。
        val target = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        activity.requestedOrientation = target
        activity.window?.decorView?.post {
            activity.requestedOrientation = target
        }
    }

    fun saveProgress() {
        if (pages.isNotEmpty() && pagerState.currentPage <= pages.lastIndex) {
            prefs.edit().putInt(progressKey(comic.uri), pagerState.currentPage).apply()
        }
    }

    // 返回键和返回手势都直接退出阅读页，并保存阅读位置：一次返回就退，不做二次确认。
    // 只忽略同一次手势被系统重复投递的返回（300 毫秒内），避免一下连退两级。
    var lastBackAt by remember(comic.uri) { mutableLongStateOf(0L) }
    BackHandler {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastBackAt < 300L) return@BackHandler
        lastBackAt = now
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
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window?.navigationBarDividerColor = Color.Transparent.toArgb()
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window?.isNavigationBarContrastEnforced = false
        }
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            window?.statusBarColor = Color.White.toArgb()
            window?.navigationBarColor = Color.White.toArgb()
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                window?.isNavigationBarContrastEnforced = true
            }
            controller?.isAppearanceLightStatusBars = true
            controller?.isAppearanceLightNavigationBars = true
        }
    }

    // 阅读页左右滑翻页时，从屏幕边缘起手会被手势导航当成“返回”，把阅读页关掉退回书架/详情页，
    // 接着一点就打开了别的漫画。这里把手势导航的排除区域设在阅读区域（左右边缘中部一带），
    // 系统返回键（三键/硬件返回）仍然可用。系统对每条边的排除长度有 200dp 上限。
    val readerDensity = LocalDensity.current
    DisposableEffect(view, comic.uri) {
        val bandPx = with(readerDensity) { 200.dp.toPx() }.toInt()
        val applyExclusion: () -> Unit = {
            if (android.os.Build.VERSION.SDK_INT >= 29 && view.width > 0 && view.height > 0) {
                val h = view.height
                val band = bandPx.coerceIn(1, h)
                val top = (h - band) / 2
                view.setSystemGestureExclusionRects(
                    listOf(android.graphics.Rect(0, top, view.width, top + band))
                )
            }
        }
        applyExclusion()
        val listener = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyExclusion()
        }
        view.addOnLayoutChangeListener(listener)
        onDispose {
            view.removeOnLayoutChangeListener(listener)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                view.setSystemGestureExclusionRects(emptyList())
            }
        }
    }

    // 应用阅读方向设置；离开阅读器时恢复为通用设置的方向。
    LaunchedEffect(orientationMode) {
        applyOrientation(orientationMode)
    }
    // 从后台回到阅读页时也重新按阅读设置强制一次方向，避免被通用设置覆盖。
    val readerLifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(readerLifecycleOwner, orientationMode) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) applyOrientation(orientationMode)
        }
        readerLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { readerLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(Unit) {
        onDispose { applyOrientationMode(context, generalOrientationMode(prefs)) }
    }



    LaunchedEffect(comic.uri, reloadToken) {
        val cached = if (reloadToken == 0) cachedPageTable(comic.key)?.takeIf { pageTableStillUsable(it) } else null
        if (cached != null && cached.pages.isNotEmpty()) {
            // 再次进入：直接用内存里的页表，立即可翻页
            pages = cached.pages
            archive = cached.archive
            loading = false
            failure = null
            notice = if (cached.archive == null) SOURCE_LOST_NOTICE else null
            initialPageApplied = false
            if (cached.archive == null) dropPageTable(comic.key)
            return@LaunchedEffect
        }
        loading = true
        failure = null
        notice = null
        initialPageApplied = false
        pendingTarget = -1
        pages = emptyList()
        archive = null
        try {
            val loaded = withContext(Dispatchers.IO) {
                // 只读 ZIP 中央目录（必要时建立本地副本）拿到权威页表，不解压整本漫画。
                loadComicPages(context, comic)
            }
            pages = loaded.pages
            archive = loaded.archive
            if (loaded.pages.isNotEmpty()) putPageTable(comic.key, loaded) else dropPageTable(comic.key)
            // 清理页面缓存放到后台，避免打开大漫画时被遍历缓存目录拖慢
            scope.launch(Dispatchers.IO) { runCatching { maybeTrimPageCache(context, comic.key) } }
            if (loaded.pages.isEmpty()) {
                failure = "ZIP 中没有找到支持的图片（JPG、PNG、WEBP、BMP）。"
            } else if (loaded.archive == null) {
                // 页表仍然可信（来自清单），只是暂时读不到来源：正常展示，缺失页单独提示可重试。
                notice = SOURCE_LOST_NOTICE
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
            pendingTarget = -1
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

    // 提前把后面几页解出来并解码进内存缓存：翻页时直接出图，不会先卡一下再显示。
    val decodeWidthPx = with(LocalDensity.current) { LocalConfiguration.current.screenWidthDp.dp.roundToPx() }
    val decodeHeightPx = with(LocalDensity.current) { LocalConfiguration.current.screenHeightDp.dp.roundToPx() }
    LaunchedEffect(pagerState.currentPage, pages.size, archive, decodeWidthPx, decodeHeightPx) {
        val source = archive ?: return@LaunchedEffect
        if (pages.isEmpty() || decodeWidthPx <= 0 || decodeHeightPx <= 0) return@LaunchedEffect
        val current = pagerState.currentPage.coerceIn(0, pages.lastIndex)
        for (offset in intArrayOf(1, 2, -1)) {
            val page = pages.getOrNull(current + offset) ?: continue
            val entry = page.entry
            // 没有缓存文件时先从压缩包里解出来，再预热解码。
            if ((!page.file.isFile || page.file.length() == 0L) && entry != null) {
                withContext(Dispatchers.IO) {
                    runCatching { extractZipPage(context, source, entry, page.file) }
                }
            }
            if (!page.file.isFile || page.file.length() == 0L) continue
            val warm = ImageRequest.Builder(context)
                .data(page.file)
                .size(decodeWidthPx, decodeHeightPx)
                .allowRgb565(true)
                .build()
            context.imageLoader.enqueue(warm)
        }
    }

    // 阅读过程中按写入量触发合并清理：保护当前页与邻近页，允许淘汰远离阅读位置的冷页。
    LaunchedEffect(pagerState.currentPage, pages) {
        if (pages.isEmpty() || !consumePageWriteTrigger()) return@LaunchedEffect
        val current = pagerState.currentPage.coerceIn(0, pages.lastIndex)
        val start = (current - 2).coerceAtLeast(0)
        val end = (current + 2).coerceAtMost(pages.lastIndex)
        val keepFiles = pages.subList(start, end + 1).mapTo(HashSet()) { it.file.absolutePath }
        withContext(Dispatchers.IO) {
            runCatching { maybeTrimPageCache(context, comic.key, keepFiles, force = true) }
        }
    }

    val windowConfig = LocalConfiguration.current
    val windowIsPortrait = windowConfig.screenWidthDp <= windowConfig.screenHeightDp
    val targetIsPortrait = orientationMode == "portrait"
    val rotateReaderContent = windowIsPortrait != targetIsPortrait
    val flip180 = if (targetIsPortrait) flipPortrait else flipLandscape
    val baseRotation = if (rotateReaderContent) {
        val windowRotation = view.display?.rotation ?: android.view.Surface.ROTATION_0
        if (targetIsPortrait) {
            // 设备旋转到左侧横屏时，竖屏内容应逆时针转90°，保证竖过来看是正的。
            if (windowRotation == android.view.Surface.ROTATION_270) 90f else -90f
        } else {
            if (windowRotation == android.view.Surface.ROTATION_90) -90f else 90f
        }
    } else {
        0f
    }
    // 内容被旋转（90°/180°）后，屏幕方向和阅读画面方向不一致，翻页方向统一在这里按阅读画面换算。
    val effectiveRotation = baseRotation + if (flip180) 180f else 0f
    // 手势块常驻，用 rememberUpdatedState 读取最新的控制栏状态，避免闭包里拿到旧值。
    val showControlsState = rememberUpdatedState(showControls)

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            // 阅读页的横向滑动翻页统一在这里处理（Pager 自带的滚动关闭）：
            // 手指拖动时页面跟着走，松手吸附到目标页；旋转/翻转时按阅读画面方向换算滑动方向。
            // 这样只有一套手势处理，不会和 Pager 自己的手势互相取消动画、造成跳页或漏页。
            .pointerInput(pages.size, effectiveRotation, rotateReaderContent) {
                val rad = Math.toRadians(effectiveRotation.toDouble())
                // 阅读画面里的“向左滑”（下一页）在物理屏幕上的方向。
                val nextX = -kotlin.math.cos(rad).toFloat()
                val nextY = -kotlin.math.sin(rad).toFloat()
                val cosT = kotlin.math.cos(rad).toFloat()
                val sinT = kotlin.math.sin(rad).toFloat()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // 换到阅读画面坐标：横屏/竖屏、旋转 180° 都按阅读画面的方向算滑动。
                    val pageWidth = if (rotateReaderContent) size.height.toFloat() else size.width.toFloat()
                    val contentH = if (rotateReaderContent) size.width.toFloat() else size.height.toFloat()
                    val rx = down.position.x - size.width / 2f
                    val ry = down.position.y - size.height / 2f
                    val localY = contentH / 2f + (-rx * sinT + ry * cosT)
                    val inControlBar = showControlsState.value && localY > contentH * 0.72f
                    var totalDx = 0f
                    var totalDy = 0f
                    var dragging = false
                    var startPage = pagerState.currentPage
                    val startedAtX = down.position.x
                    val startedAtY = down.position.y
                    var upX = startedAtX
                    var upY = startedAtY
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        // 滑块、缩略图等子控件已接管这次触摸，这里不再处理。
                        if (change.isConsumed) break
                        upX = change.position.x
                        upY = change.position.y
                        totalDx += change.position.x - change.previousPosition.x
                        totalDy += change.position.y - change.previousPosition.y
                        val along = totalDx * nextX + totalDy * nextY
                        val across = -totalDx * nextY + totalDy * nextX
                        if (!dragging && !inControlBar && pages.size > 1 &&
                            abs(along) > viewConfiguration.touchSlop &&
                            abs(along) > abs(across) * 1.2f
                        ) {
                            dragging = true
                            stopPageAnimation()
                            startPage = pagerState.currentPage
                        }
                        if (dragging) {
                            if (change.pressed) {
                                // 页面跟着手指走：只改图层平移，不重新排版。
                                // along 以「下一页」为正，而图层平移要朝相反方向才能露出下一页，
                                // 所以这里取反，保证页面始终贴着手指，不会出现反向闪一下。
                                // 到第一页/最后一页时加阻尼，拖不远。
                                val overStart = along < 0f && startPage <= 0
                                val overEnd = along > 0f && startPage >= pages.lastIndex
                                val follow = -along
                                dragOffset = if (overStart || overEnd) {
                                    (follow * 0.35f).coerceIn(-pageWidth, pageWidth)
                                } else {
                                    follow.coerceIn(-pageWidth * 1.05f, pageWidth * 1.05f)
                                }
                            }
                            change.consume()
                        }
                        if (!change.pressed) break
                    }
                    if (dragging) {
                        // 用起止位置差（不是逐帧累加）判断方向，避免抖动导致方向误判。
                        val netDx = upX - startedAtX
                        val netDy = upY - startedAtY
                        val netAlong = netDx * nextX + netDy * nextY
                        val minDist = minOf(size.width, size.height) * 0.08f
                        val dest = if (abs(netAlong) >= minDist) {
                            (startPage + if (netAlong > 0) 1 else -1).coerceIn(0, pages.lastIndex)
                        } else {
                            startPage.coerceIn(0, pages.lastIndex)
                        }
                        // 松手后把这半页的位移补完，再切到目标页。
                        val endOffset = when {
                            dest == startPage -> 0f
                            dest > startPage -> -pageWidth
                            else -> pageWidth
                        }
                        dragAnimJob?.cancel()
                        pendingTarget = dest
                        dragAnimJob = scope.launch {
                            try {
                                if (dragOffset != endOffset) {
                                    androidx.compose.animation.core.animate(
                                        initialValue = dragOffset,
                                        targetValue = endOffset,
                                        animationSpec = androidx.compose.animation.core.tween(
                                            durationMillis = 180,
                                            easing = androidx.compose.animation.core.FastOutSlowInEasing
                                        )
                                    ) { value, _ -> dragOffset = value }
                                }
                                if (dest != startPage) pagerState.scrollToPage(dest)
                            } finally {
                                dragOffset = 0f
                                dragAnimJob = null
                                if (pendingTarget == dest) pendingTarget = -1
                            }
                        }
                    }
                }
            }
    ) {
        val readerBoxModifier = if (rotateReaderContent) {
            Modifier
                .requiredWidth(maxHeight)
                .requiredHeight(maxWidth)
                .graphicsLayer {
                    rotationZ = effectiveRotation
                }
        } else if (flip180) {
            Modifier
                .fillMaxSize()
                .graphicsLayer { rotationZ = 180f }
        } else {
            Modifier.fillMaxSize()
        }
        Box(
            Modifier
                .align(Alignment.Center)
                .then(readerBoxModifier)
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
                // 点击层包在 Pager 外层：点击由这里处理（左侧上一页、右侧下一页、下方呼出控制栏），
                // 横向拖动翻页由最外层的统一手势处理，Pager 本身不接收手势（userScrollEnabled=false）。
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(pages.size, showControls) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var moved = false
                                var upPos = down.position
                                val moveSlop = viewConfiguration.touchSlop
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    upPos = change.position
                                    val dx = upPos.x - down.position.x
                                    val dy = upPos.y - down.position.y
                                    if (dx * dx + dy * dy > moveSlop * moveSlop) moved = true
                                    if (!change.pressed) {
                                        if (!moved) {
                                            val w = size.width.toFloat().coerceAtLeast(1f)
                                            val h = size.height.toFloat().coerceAtLeast(1f)
                                            val xRatio = upPos.x / w
                                            val yRatio = upPos.y / h
                                            if (showControls) {
                                                showControls = false
                                            } else {
                                                when {
                                                    yRatio > 0.75f -> showControls = true
                                                    xRatio < 0.33f -> turnPage(-1)
                                                    xRatio > 0.67f -> turnPage(1)
                                                    else -> showSettings = true
                                                }
                                            }
                                        }
                                        break
                                    }
                                }
                            }
                        }
                ) {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier
                            .fillMaxSize()
                            // 拖动位移只作用在图层上，翻页更跟手；位移在页面坐标系里，旋转后方向自然正确。
                            .graphicsLayer {
                                translationX = dragOffset
                            },
                        beyondViewportPageCount = 2,
                        // 拖动和点击翻页都由外层统一手势处理，Pager 自己不再接管触摸，
                        // 否则 Pager 的手势会取消我们发起的翻页动画，快速翻页时丢页或错位。
                        userScrollEnabled = false
                    ) { index ->
                        ReaderPage(
                            comic = comic,
                            archive = archive,
                            page = pages[index],
                            scaleMode = scaleMode,
                            targetWidth = decodeWidthPx,
                            targetHeight = decodeHeightPx
                        )
                    }
                }

                if (notice != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = if (showControls) 76.dp else 16.dp, start = 16.dp, end = 16.dp)
                            .background(Color.Black.copy(alpha = 0.72f), RectangleShape)
                            .padding(start = 12.dp, end = 4.dp)
                    ) {
                        Text(
                            notice.orEmpty(),
                            color = Color.White,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        TextButton(onClick = {
                            notice = null
                            reloadToken++
                        }) {
                            Text("重试", color = Color.White, fontSize = 13.sp)
                        }
                    }
                }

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
                                modifier = Modifier.padding(end = 16.dp)
                            )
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
                        archive = archive,
                        pages = pages,
                        currentPage = pagerState.currentPage,
                        onPageSelected = { target ->
                            if (pages.isNotEmpty()) {
                                stopPageAnimation()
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
                                OrientationOptionWithFlip(
                                    label = "竖屏",
                                    selected = orientationMode == "portrait",
                                    flipped = flipPortrait,
                                    onClick = {
                                        orientationMode = "portrait"
                                        prefs.edit().putString(orientationPrefKey, "portrait").apply()
                                        // 即使之前已经是竖屏，也再强制一次，覆盖通用设置的横屏。
                                        applyOrientation("portrait")
                                    },
                                    onFlip = {
                                        orientationMode = "portrait"
                                        prefs.edit().putString(orientationPrefKey, "portrait").apply()
                                        flipPortrait = !flipPortrait
                                        prefs.edit().putBoolean(flipPortraitKey, flipPortrait).apply()
                                        applyOrientation("portrait")
                                    }
                                )
                                OrientationOptionWithFlip(
                                    label = "横屏",
                                    selected = orientationMode == "landscape",
                                    flipped = flipLandscape,
                                    onClick = {
                                        orientationMode = "landscape"
                                        prefs.edit().putString(orientationPrefKey, "landscape").apply()
                                        applyOrientation("landscape")
                                    },
                                    onFlip = {
                                        orientationMode = "landscape"
                                        prefs.edit().putString(orientationPrefKey, "landscape").apply()
                                        flipLandscape = !flipLandscape
                                        prefs.edit().putBoolean(flipLandscapeKey, flipLandscape).apply()
                                        applyOrientation("landscape")
                                    }
                                )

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
                        confirmButton = {}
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
}

@Composable
private fun BottomPageBar(
    comic: Comic,
    archive: ComicArchive?,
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
                        archive = archive,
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
    archive: ComicArchive?,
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
        val ok = try {
            withContext(Dispatchers.IO) {
                markPageAccessed(page.file)
                if (!ready) {
                    val entry = page.entry
                    val source = archive
                    if (entry != null && source != null) {
                        runCatching { extractZipPage(context, source, entry, page.file) }
                    }
                }
                page.file.isFile && page.file.length() > 0L
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (ok) ready = true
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
    archive: ComicArchive?,
    page: ComicPage,
    scaleMode: String,
    targetWidth: Int,
    targetHeight: Int
) {
    val context = LocalContext.current
    var ready by remember(page.file.absolutePath) {
        mutableStateOf(page.file.isFile && page.file.length() > 0L)
    }
    var failed by remember(page.file.absolutePath) { mutableStateOf(false) }
    var errorMessage by remember(page.file.absolutePath) { mutableStateOf<String?>(null) }
    var retryToken by remember(page.file.absolutePath) { mutableIntStateOf(0) }

    LaunchedEffect(page.file.absolutePath, retryToken) {
        failed = false
        errorMessage = null
        val retrying = retryToken > 0
        val result = try {
            withContext(Dispatchers.IO) {
                val source = archive
                val entry = page.entry
                val existing = page.file.isFile && page.file.length() > 0L
                // 重试时先确认旧缓存本身没坏：截断或解码失败的缓存会在这里被丢掉，再从来源重新解压。
                if (existing && retrying) validateCachedPage(page.file)
                val usable = page.file.isFile && page.file.length() > 0L
                if (!usable && entry != null && source != null) {
                    extractZipPage(context, source, entry, page.file, force = retrying)
                } else if (usable) {
                    markPageAccessed(page.file)
                }
                page.file.isFile && page.file.length() > 0L
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorMessage = e.message
            false
        }
        if (result) {
            ready = true
        } else {
            ready = false
            failed = true
            if (errorMessage == null) {
                errorMessage = when {
                    page.entry == null -> "这一页还没有缓存，原始文件暂时读不到，恢复来源后可重试。"
                    archive == null -> "原始文件暂时无法读取，可稍后点重试。"
                    else -> "这一页无法打开，可点重试重新解压。"
                }
            }
        }
    }

    // 漫画页通常不透明，允许 RGB_565 解码可把单页内存占用减半。
    // 显式指定解码尺寸，和预取请求保持一致，预解码过的页翻页时能直接命中内存缓存。
    val request = remember(page.file.absolutePath, ready, retryToken, targetWidth, targetHeight) {
        ImageRequest.Builder(context)
            .data(page.file)
            .size(targetWidth, targetHeight)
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
            failed -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(24.dp)
            ) {
                Text(
                    errorMessage ?: "这一页图片无法打开",
                    color = Color.White,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                OutlinedButton(
                    onClick = { retryToken++ },
                    shape = RectangleShape
                ) {
                    Text("重试", color = Color.White)
                }
            }
            !ready -> CircularProgressIndicator(color = Color.White)
            else -> AsyncImage(
                model = request,
                contentDescription = page.name,
                modifier = imageModifier,
                contentScale = contentScale,
                onError = {
                    errorMessage = "图片解码失败，可重试或检查文件是否损坏"
                    failed = true
                }
            )
        }
    }
}
@Composable
private fun OrientationOptionWithFlip(
    label: String,
    selected: Boolean,
    flipped: Boolean,
    onClick: () -> Unit,
    onFlip: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(10.dp))
        Text(label, fontSize = 16.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onFlip) {
            Text(
                if (flipped) "已旋转180°" else "旋转180°",
                fontSize = 14.sp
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
