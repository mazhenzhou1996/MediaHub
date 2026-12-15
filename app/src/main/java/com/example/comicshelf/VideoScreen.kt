package com.example.comicshelf

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.widget.Toast
import androidx.compose.foundation.text.selection.SelectionContainer
import android.media.AudioManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import coil.compose.AsyncImage
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VideoSection(
    folderUri: Uri?,
    onPickFolder: () -> Unit,
    onMenu: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, 0) }
    var videos by remember { mutableStateOf(LibraryCache.loadMedia(context, "videos")) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var scanToken by remember { mutableStateOf(0) }
    val tagsByItem = remember { mutableStateMapOf<String, List<String>>() }
    val authorByItem = remember { mutableStateMapOf<String, String>() }
    val viewsByItem = remember { mutableStateMapOf<String, Int>() }
    val scope = rememberCoroutineScope()
    var detailUri by rememberSaveable { mutableStateOf<String?>(null) }
    var playingUri by rememberSaveable { mutableStateOf<String?>(null) }

    fun tagsFor(item: MediaItem): List<String> = tagsByItem[item.key].orEmpty()

    fun authorFor(item: MediaItem): String = authorByItem[item.key].orEmpty()

    fun viewsFor(item: MediaItem): Int = viewsByItem[item.key] ?: 0

    fun bumpViews(item: MediaItem) {
        val value = viewsFor(item) + 1
        viewsByItem[item.key] = value
        prefs.edit().putInt("vviews_${item.key}", value).apply()
    }

    fun updateTags(item: MediaItem, tags: List<String>) {
        val cleaned = tags.map(String::trim).filter { it.isNotEmpty() }.distinct()
        tagsByItem[item.key] = cleaned
        writeTags(prefs, item.uri, cleaned)
        val author = authorByItem[item.key].orEmpty()
        scope.launch(Dispatchers.IO) {
            MetaStore.write(context, item.uri, item.fileName, FileMeta(cleaned, author))
        }
    }

    fun updateAuthor(item: MediaItem, author: String) {
        authorByItem[item.key] = author
        scope.launch(Dispatchers.IO) {
            MetaStore.write(
                context,
                item.uri,
                item.fileName,
                FileMeta(tagsByItem[item.key].orEmpty(), author)
            )
        }
    }

    LaunchedEffect(folderUri, scanToken) {
        val uri = folderUri ?: return@LaunchedEffect
        // 缓存优先：切回视频分区时直接用上次的列表，不再整目录重扫（这就是"切回来卡一下"）。
        if (scanToken == 0 && videos.isNotEmpty() &&
            LibraryCache.folderOf(context, "videos") == uri.toString()
        ) {
            videos.forEach {
                tagsByItem[it.key] = readTags(prefs, it.uri)
                viewsByItem[it.key] = prefs.getInt("vviews_${it.key}", 0)
            }
            loading = false
            return@LaunchedEffect
        }
        loading = videos.isEmpty()
        message = null
        try {
            val found = withContext(Dispatchers.IO) {
                scanMediaFiles(context, uri, VIDEO_EXTENSIONS).also { list ->
                    pruneVideoCovers(context, list.map { it.key }.toSet())
                }
            }
            videos = found
            withContext(Dispatchers.IO) {
                LibraryCache.saveMedia(context, "videos", found)
                LibraryCache.saveFolder(context, "videos", uri)
            }
            tagsByItem.clear()
            authorByItem.clear()
            // 侧车元数据逐个都要遍历一次目录，放在主线程会让书架首屏卡住。
            val metas = withContext(Dispatchers.IO) {
                found.map { runCatching { MetaStore.read(context, it.uri, it.fileName) }.getOrNull() }
            }
            found.forEachIndexed { index, media ->
                tagsByItem[media.key] = readTags(prefs, media.uri)
                viewsByItem[media.key] = prefs.getInt("vviews_${media.key}", 0)
                val meta = metas.getOrNull(index)
                if (meta != null) {
                    if (meta.tags.isNotEmpty()) tagsByItem[media.key] = meta.tags
                    if (meta.author.isNotBlank()) authorByItem[media.key] = meta.author
                }
            }
            if (found.isEmpty()) message = "这个文件夹第一层没有视频文件。"
        } catch (e: SecurityException) {
            videos = emptyList()
            tagsByItem.clear()
            message = "没有访问该文件夹的权限，请重新选择文件夹。"
        } catch (e: Exception) {
            videos = emptyList()
            tagsByItem.clear()
            message = "扫描失败：${e.message ?: "未知错误"}"
        } finally {
            loading = false
        }
    }

    val playing = videos.firstOrNull { it.uri.toString() == playingUri }
    if (playing != null) {
        VideoPlayerScreen(item = playing, onBack = { playingUri = null })
        return
    }

    val detail = videos.firstOrNull { it.uri.toString() == detailUri }
    if (detail != null) {
        MediaDetailScreen(
            kind = MediaKind.VIDEO,
            item = detail,
            tags = tagsFor(detail),
            views = viewsFor(detail),
            author = authorFor(detail),
            onEditAuthor = { updateAuthor(detail, it) },
            onBack = { detailUri = null },
            onStart = { playingUri = detail.uri.toString() },
            onAddTag = { updateTags(detail, tagsFor(detail) + it) },
            onRemoveTag = { updateTags(detail, tagsFor(detail) - it) }
        )
        return
    }

    MediaShelfScreen(
        kind = MediaKind.VIDEO,
        items = videos,
        loading = loading,
        message = message,
        folderUri = folderUri,
        tagsFor = ::tagsFor,
        onMenu = onMenu,
        onPickFolder = onPickFolder,
        onRescan = { scanToken++ },
        onOpen = {
            bumpViews(it)
            detailUri = it.uri.toString()
        },
        viewsFor = ::viewsFor
    )
}

@Composable
internal fun MediaEmptyHint(
    title: String,
    buttonText: String,
    onPick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(16.dp))
            Button(onClick = onPick, shape = RectangleShape) { Text(buttonText) }
        }
    }
}

@Composable
private fun VideoCard(item: MediaItem, onOpen: () -> Unit) {
    val context = LocalContext.current
    val cover = remember(item.key) { videoCoverFile(context, item) }
    var ready by remember(item.key) { mutableStateOf(cover.isFile) }

    LaunchedEffect(item.key) {
        if (!ready) {
            withContext(Dispatchers.IO) { runCatching { ensureVideoCover(context, item) } }
            ready = cover.isFile
        }
    }

    Column(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Box(
            Modifier.fillMaxWidth()
                .aspectRatio(16f / 10f)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "视频",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (ready && cover.isFile) {
                AsyncImage(
                    model = cover,
                    contentDescription = item.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            }
            Surface(
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                color = Color.Black.copy(alpha = 0.62f),
                shape = RectangleShape
            ) {
                Text(
                    formatSize(item.size),
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            item.name,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
    }
}

/**
 * 视频解码引擎：用 LibVLC 软/硬解，AVI、WMV、FLV、RMVB、MKV 这些系统 MediaPlayer 放不了的容器也能播。
 * 对外保持和原来 MediaPlayer 差不多的调用方式，方便界面层不用大改。
 */
internal class VlcEngine(private val context: Context) {
    // -vv：把解码/渲染日志打到 logcat（tag=VLC），AVI/WMV 出问题时好定位。
    val libVlc = LibVLC(
        context.applicationContext,
        arrayListOf("--no-drop-late-frames", "--no-skip-frames")
    )
    val player = MediaPlayer(libVlc)

    var onPrepared: (() -> Unit)? = null
    var onCompleted: (() -> Unit)? = null
    var onFailed: ((String) -> Unit)? = null
    var onSize: ((Int, Int) -> Unit)? = null
    var onLengthChanged: ((Long) -> Unit)? = null

    val currentPosition: Long get() = runCatching { player.time.coerceAtLeast(0L) }.getOrDefault(0L)
    val duration: Long get() = runCatching { player.length.coerceAtLeast(0L) }.getOrDefault(0L)
    val isPlaying: Boolean get() = runCatching { player.isPlaying }.getOrDefault(false)

    init {
        runCatching {
            player.setEventListener { event ->
                when (event.type) {
                    MediaPlayer.Event.Playing -> onPrepared?.invoke()
                    MediaPlayer.Event.EndReached -> onCompleted?.invoke()
                    MediaPlayer.Event.LengthChanged -> onLengthChanged?.invoke(event.lengthChanged)
                    MediaPlayer.Event.EncounteredError -> onFailed?.invoke("无法播放该视频（格式不支持）")
                }
            }
        }
    }

    private var videoLayout: VLCVideoLayout? = null

    fun attach(layout: VLCVideoLayout) {
        videoLayout = layout
        // 用 TextureView 输出：SurfaceView 在 Compose 里经常黑屏（有声音没画面）。
        runCatching { player.attachViews(layout, null, false, true) }
    }

    private var pfd: android.os.ParcelFileDescriptor? = null

    fun load(uri: Uri, softwareOnly: Boolean = false) {
        // content:// 直接交给 VLC 打不开，先拿到文件描述符再让它按 fd 打开。
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("无法打开视频文件")
        pfd = descriptor
        val media = Media(libVlc, descriptor.fileDescriptor)
        // 关掉硬解：AVI/WMV 这类老编码走 MediaCodec 会黑屏，软解更稳。
        runCatching { media.setHWDecoderEnabled(false, false) }
        player.media = media
        runCatching { media.release() }
        player.play()
    }

    fun play() {
        runCatching { player.play() }
    }

    fun pause() {
        runCatching { player.pause() }
    }

    fun seekTo(ms: Int) {
        runCatching { player.time = ms.coerceAtLeast(0).toLong() }
    }

    /** 把当前画面抓成一张位图（AVI/WMV 取不到帧时用它兜底生成封面）。 */
    fun captureFrame(): android.graphics.Bitmap? {
        val root = videoLayout ?: return null
        fun findTexture(view: android.view.View): android.view.TextureView? {
            if (view is android.view.TextureView) return view
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) {
                    findTexture(view.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
        val texture = findTexture(root) ?: return null
        return runCatching { texture.bitmap }.getOrNull()
    }

    fun release() {
        runCatching { player.stop() }
        runCatching { player.detachViews() }
        runCatching { player.release() }
        runCatching { libVlc.release() }
        runCatching { pfd?.close() }
        pfd = null
    }
}

@Composable
internal fun VideoPlayerScreen(item: MediaItem, onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, 0) }
    val progressKey = "vpos_${item.key}"
    val rememberPosition = remember(item.key) { prefs.getBoolean("remember_position_video", true) }
    val savedPosition = remember(item.key) {
        if (rememberPosition) prefs.getLong(progressKey, 0L) else 0L
    }
    val videoOrientation = remember(item.key) {
        prefs.getString("video_orientation", "system") ?: "system"
    }

    var prepared by remember(item.key) { mutableStateOf(false) }
    var playing by remember(item.key) { mutableStateOf(false) }
    var finished by remember(item.key) { mutableStateOf(false) }
    var durationMs by remember(item.key) { mutableIntStateOf(0) }
    var positionMs by remember(item.key) { mutableIntStateOf(0) }
    var sliderValue by remember(item.key) { mutableFloatStateOf(0f) }
    var sliding by remember(item.key) { mutableStateOf(false) }
    var controlsVisible by remember(item.key) { mutableStateOf(true) }
    var showDrawer by remember(item.key) { mutableStateOf(false) }
    var coverMessage by remember(item.key) { mutableStateOf<String?>(null) }
    var error by remember(item.key) { mutableStateOf<String?>(null) }
    var videoWidth by remember(item.key) { mutableIntStateOf(0) }
    var videoHeight by remember(item.key) { mutableIntStateOf(0) }
    var attempt by remember(item.key) { mutableIntStateOf(0) }

    val player = remember(item.key) { VlcEngine(context) }
    val audioManager = remember {
        context.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
    }

    fun persistProgress() {
        if (!prepared || !rememberPosition) return
        val pos = player.currentPosition.toInt()
        val dur = player.duration.toInt()
        val value = if (dur > 0 && pos >= dur - 3000) 0L else pos.toLong()
        prefs.edit().putLong(progressKey, value).apply()
    }

    DisposableEffect(player) {
        onDispose {
            persistProgress()
            player.release()
        }
    }

    BackHandler { onBack() }

    // 播放页方向由设置决定；离开播放页后恢复为跟随系统。
    // manualOrientation 记录用户点旋转按钮后的方向，避免重组时被设置覆盖。
    var manualOrientation by rememberSaveable(item.key) { mutableStateOf<String?>(null) }
    LaunchedEffect(videoOrientation, manualOrientation) {
        val activity = context as? android.app.Activity ?: return@LaunchedEffect
        activity.requestedOrientation = when (manualOrientation ?: videoOrientation) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            (context as? android.app.Activity)?.requestedOrientation =
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    val configuration = LocalConfiguration.current

    // 进度条右侧的旋转按钮：在横屏/竖屏之间切换。
    fun toggleOrientation() {
        manualOrientation =
            if (configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                "portrait"
            } else {
                "landscape"
            }
    }

    // 播放页黑底，状态栏/导航栏切黑。
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? android.app.Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        window?.statusBarColor = Color.Black.toArgb()
        window?.navigationBarColor = Color.Black.toArgb()
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            window?.statusBarColor = Color.White.toArgb()
            window?.navigationBarColor = Color.White.toArgb()
            controller?.isAppearanceLightStatusBars = true
            controller?.isAppearanceLightNavigationBars = true
        }
    }

    LaunchedEffect(item.key, attempt) {
        error = null
        prepared = false
        playing = false
        finished = false
        durationMs = 0
        positionMs = 0
        val resume = if (attempt == 0) savedPosition else 0L
        player.onPrepared = {
            durationMs = player.duration.toInt()
            prepared = true
            if (resume > 2000L && (durationMs <= 0 || resume < durationMs - 5000L)) {
                player.seekTo(resume.toInt())
                positionMs = resume.toInt()
            }
            playing = true
            controlsVisible = true
        }
        player.onLengthChanged = { length ->
            if (length > 0) durationMs = length.toInt()
        }
        player.onSize = { width, height ->
            videoWidth = width
            videoHeight = height
        }
        player.onCompleted = {
            playing = false
            finished = true
            controlsVisible = true
            prefs.edit().putLong(progressKey, 0L).apply()
        }
        player.onFailed = { text ->
            error = text
            playing = false
        }
        val ext = item.fileName.substringAfterLast('.', "").lowercase()
        val softwareOnly = ext in setOf("avi", "wmv", "rmvb", "rm", "flv")
        runCatching { player.load(item.uri, softwareOnly) }
            .onFailure { error = "无法播放该视频：${it.message ?: "未知错误"}" }
    }

    LaunchedEffect(playing, prepared) {
        while (prepared && playing) {
            positionMs = player.currentPosition.toInt()
            if (durationMs <= 0) {
                val d = player.duration
                if (d > 0) durationMs = d.toInt()
            }
            delay(500)
        }
    }

    // 没有封面的视频（AVI/WMV 常见）：播到第一屏有画面时截一张，存成封面。
    LaunchedEffect(prepared, playing) {
        if (!prepared) return@LaunchedEffect
        val target = videoCoverFile(context, item)
        if (target.isFile && target.length() > 0L) return@LaunchedEffect
        var waited = 0
        while (waited < 6000 && player.currentPosition < 1200L) {
            delay(300)
            waited += 300
            if (!player.isPlaying) break
        }
        val frame = runCatching { player.captureFrame() }.getOrNull()
        if (frame != null) {
            withContext(Dispatchers.IO) {
                runCatching { saveVideoCoverFromBitmap(context, item, frame) }
                frame.recycle()
            }
        }
    }

    // 播放中控制条 3 秒后自动隐藏。
    LaunchedEffect(controlsVisible, playing) {
        if (controlsVisible && playing) {
            delay(3000)
            if (playing) controlsVisible = false
        }
    }

    fun togglePlay() {
        if (!prepared) return
        if (playing) {
            player.pause()
            playing = false
            persistProgress()
        } else {
            if (finished) {
                player.seekTo(0)
                finished = false
                positionMs = 0
            }
            player.play()
            playing = true
            controlsVisible = true
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // LibVLC 负责把画面画到 VLCVideoLayout 里，自己处理黑边与比例。
        AndroidView(
            factory = { ctx ->
                VLCVideoLayout(ctx).also { layout ->
                    layout.setBackgroundColor(android.graphics.Color.BLACK)
                    player.attach(layout)
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // 手势层：轻点显示/隐藏控制条；左半屏上下滑=音量、右半屏上下滑=亮度；左右滑=快退/快进。
        var gestureMode by remember { mutableStateOf<String?>(null) }
        var volumeLevel by remember { mutableIntStateOf(0) }
        var brightnessLevel by remember {
            mutableFloatStateOf(
                ((context as? android.app.Activity)?.window?.attributes?.screenBrightness
                    ?: -1f).takeIf { it >= 0f } ?: 0.5f
            )
        }
        var seekPreviewMs by remember { mutableIntStateOf(0) }
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(item.key, prepared) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var moved = false
                        var mode: String? = null
                        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            .coerceAtLeast(1)
                        val startVolume =
                            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        val startBrightness = brightnessLevel
                        val startPosition = positionMs
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: break
                            val dx = change.position.x - down.position.x
                            val dy = change.position.y - down.position.y
                            if (!moved && (abs(dx) > 24f || abs(dy) > 24f)) {
                                moved = true
                                mode = when {
                                    abs(dx) > abs(dy) -> "seek"
                                    down.position.x < size.width / 2f -> "volume"
                                    else -> "brightness"
                                }
                                gestureMode = mode
                                volumeLevel = startVolume
                                seekPreviewMs = startPosition
                            }
                            if (moved) {
                                change.consume()
                                when (mode) {
                                    "seek" -> {
                                        // 整屏宽 ≈ 90 秒，左滑后退、右滑前进。
                                        val delta =
                                            dx / size.width.toFloat() * 90_000f
                                        seekPreviewMs = (startPosition + delta.toInt())
                                            .coerceIn(0, durationMs.coerceAtLeast(0))
                                    }
                                    "volume" -> {
                                        val target = (startVolume -
                                            dy / size.height.toFloat() * maxVolume)
                                            .roundToInt().coerceIn(0, maxVolume)
                                        if (target != startVolume || target != volumeLevel) {
                                            runCatching {
                                                audioManager.setStreamVolume(
                                                    AudioManager.STREAM_MUSIC, target, 0
                                                )
                                            }
                                        }
                                        volumeLevel = target
                                    }
                                    "brightness" -> {
                                        val target = (startBrightness -
                                            dy / size.height.toFloat()).coerceIn(0.02f, 1f)
                                        brightnessLevel = target
                                        (context as? android.app.Activity)?.window?.let { win ->
                                            val attrs = win.attributes
                                            attrs.screenBrightness = target
                                            win.attributes = attrs
                                        }
                                    }
                                }
                            }
                            if (!change.pressed) {
                                if (!moved) {
                                    if (showDrawer) showDrawer = false
                                    else controlsVisible = !controlsVisible
                                } else if (mode == "seek") {
                                    runCatching { player.seekTo(seekPreviewMs) }
                                    positionMs = seekPreviewMs
                                }
                                gestureMode = null
                                break
                            }
                        }
                    }
                }
        )

        // 手势进行中的浮层提示。
        gestureMode?.let { mode ->
            val label = when (mode) {
                "volume" -> "音量 ${(volumeLevel * 100 / audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1))}%"
                "brightness" -> "亮度 ${(brightnessLevel * 100).roundToInt()}%"
                else -> {
                    val signed = seekPreviewMs - positionMs
                    val prefix = if (signed >= 0) "+" else "−"
                    "${formatDuration(seekPreviewMs.toLong())} / ${formatDuration(durationMs.toLong())}　$prefix${abs(signed) / 1000} 秒"
                }
            }
            Box(
                Modifier
                    .align(
                        when (mode) {
                            "volume" -> Alignment.CenterStart
                            "brightness" -> Alignment.CenterEnd
                            else -> Alignment.Center
                        }
                    )
                    .padding(horizontal = 24.dp)
                    .background(Color.Black.copy(alpha = 0.62f), RectangleShape)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Text(label, color = Color.White, style = MaterialTheme.typography.titleMedium)
            }
        }

        if (!prepared && error == null) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = Color.White)
                Spacer(Modifier.height(12.dp))
                Text("正在加载…", color = Color.White)
            }
        }

        error?.let { text ->
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(text, color = Color.White)
                Spacer(Modifier.height(16.dp))
                Row {
                    Button(onClick = { attempt++ }, shape = RectangleShape) { Text("重试") }
                    Spacer(Modifier.width(12.dp))
                    // 系统解码器不支持 AVI/WMV 等容器时，交给能软解的应用（如夸克）播放。
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(item.uri, "video/*")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { context.startActivity(intent) }.onFailure {
                                Toast.makeText(
                                    context,
                                    "没有能打开这个格式的应用",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        shape = RectangleShape
                    ) { Text("用其他应用打开") }
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(onClick = onBack, shape = RectangleShape) { Text("返回") }
                }
            }
        }

        if (controlsVisible && error == null) {
            // 注意：这层只负责画，不装 clickable —— 装了会把下面的手势/点击层拦死，
            // 导致控制栏显示时左右滑快进、上下滑音量亮度都失效。点击交给下面的手势层处理。
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.38f))
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回", tint = Color.White)
                    }
                    // 长按可选中、复制文件名。
                    SelectionContainer(modifier = Modifier.weight(1f)) {
                        Text(
                            item.name,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }

                Box(
                    Modifier
                        .align(Alignment.Center)
                        .size(76.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { togglePlay() },
                    contentAlignment = Alignment.Center
                ) {
                    if (playing) {
                        PauseBarsIcon(Color.White, Modifier.size(46.dp))
                    } else {
                        PlayTriangleIcon(Color.White, Modifier.size(46.dp))
                    }
                }

                Column(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            formatDuration(if (sliding) sliderValue.toLong() else positionMs.toLong()),
                            color = Color.White,
                            style = MaterialTheme.typography.bodySmall
                        )
                        ThinSlider(
                            value = if (sliding) sliderValue else positionMs.toFloat(),
                            valueRange = 0f..(durationMs.coerceAtLeast(1)).toFloat(),
                            onValueChange = {
                                sliding = true
                                sliderValue = it
                            },
                            onValueChangeFinished = {
                                runCatching { player.seekTo(sliderValue.roundToInt()) }
                                positionMs = sliderValue.roundToInt()
                                sliding = false
                            },
                            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                            color = Color.White
                        )
                        Text(
                            formatDuration(durationMs.toLong()),
                            color = Color.White,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Row(
                        // 左右各留 20dp：按钮离屏幕边框远一点，避免贴边误触。
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { togglePlay() }) {
                            if (playing) {
                                PauseBarsIcon(Color.White, Modifier.size(28.dp))
                            } else {
                                PlayTriangleIcon(Color.White, Modifier.size(28.dp))
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (finished) {
                            Text(
                                "播放结束",
                                color = Color.White.copy(alpha = 0.8f),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        IconButton(onClick = { toggleOrientation() }) {
                            RotateIcon(Color.White, Modifier.size(24.dp))
                        }
                        // 播放设置：挪到旋转按钮右边（原来在右上角），与旋转按钮同排。
                        IconButton(onClick = { showDrawer = !showDrawer }) {
                            Icon(
                                Icons.Default.Settings,
                                contentDescription = "播放设置",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }
        }

        // 右上角齿轮 → 右侧设置抽屉
        AnimatedVisibility(
            visible = showDrawer,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(360.dp),
                color = Color(0xFF1A1A1A)
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(24.dp)
                ) {
                    Text(
                        "播放设置",
                        color = Color.White,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(20.dp))
                    OutlinedButton(
                        onClick = {
                            runCatching { player.pause() }
                            playing = false
                            val position = player.currentPosition.toInt()
                            val ok = setVideoCover(context, item, position)
                            coverMessage = if (ok) "已把当前画面设为封面" else "设置封面失败"
                            showDrawer = false
                        },
                        shape = RectangleShape
                    ) {
                        Text("设为封面", color = Color.White)
                    }
                    coverMessage?.let {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            it,
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }
    }
}
