package com.example.mediahub

import android.content.Context
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.draw.clip
import kotlin.math.abs
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

private val NOVEL_CHAPTER_REGEX = Regex(
    """^(第\s*[0-9一二三四五六七八九十百千万零两]+\s*[章节回卷部篇集]|序章|楔子|番外|尾声|Chapter\s+\d+)""",
    RegexOption.IGNORE_CASE
)

private val novelChapterCountCache = ConcurrentHashMap<String, Int>()

internal data class NovelDocument(
    val lines: List<String>,
    val chapters: List<Pair<Int, String>>
)

/** 统一小说分行、清理和章节识别规则，供阅读器与详情页复用。 */
internal fun parseNovelDocument(text: String): NovelDocument {
    // 单遍扫描：不再先 split 出全部行、再 map 出一份新列表，避免大文件同时存在多份副本。
    val lines = ArrayList<String>(text.length / 40 + 16)
    val chapters = ArrayList<Pair<Int, String>>()
    var start = 0
    while (start <= text.length) {
        val newline = text.indexOf('\n', start)
        val end = if (newline < 0) text.length else newline
        val line = text.substring(start, end).trim()
        if (line.isNotEmpty()) {
            if (line.length <= 40 && NOVEL_CHAPTER_REGEX.containsMatchIn(line)) {
                chapters += lines.size to line
            }
            lines += line
        }
        if (newline < 0) break
        start = newline + 1
    }
    return NovelDocument(lines, chapters)
}

/** 小说正文短期复用：只保留最近打开的一本，详情页统计章节后进入正文不必重新读取和解析。 */
private const val NOVEL_DOCUMENT_CACHE_LIMIT = 1

private val novelDocumentCache =
    object : LinkedHashMap<String, NovelDocument>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NovelDocument>?): Boolean =
            size > NOVEL_DOCUMENT_CACHE_LIMIT
    }

private val novelLoading = HashMap<String, CompletableDeferred<NovelDocument>>()

/**
 * 读取并解析一本书，供详情页和阅读器共用。
 * 同一本书正在解析时复用同一个任务；解析结果短期保留，避免重复读全文。
 */
internal suspend fun loadNovelDocument(context: Context, item: MediaItem): NovelDocument {
    val key = item.key
    synchronized(novelDocumentCache) { novelDocumentCache[key] }?.let { return it }

    val deferred = CompletableDeferred<NovelDocument>()
    val owner = synchronized(novelLoading) {
        val current = novelLoading[key]
        if (current != null) {
            current
        } else {
            novelLoading[key] = deferred
            deferred
        }
    }
    if (owner !== deferred) return owner.await()

    try {
        val text = withContext(Dispatchers.IO) { loadNovelText(context, item) }
        val parsed = withContext(Dispatchers.Default) { parseNovelDocument(text) }
        novelChapterCountCache[key] = parsed.chapters.size
        synchronized(novelDocumentCache) { novelDocumentCache[key] = parsed }
        deferred.complete(parsed)
        return parsed
    } catch (e: Exception) {
        deferred.completeExceptionally(e)
        throw e
    } finally {
        synchronized(novelLoading) { novelLoading.remove(key) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NovelSection(
    folderUri: Uri?,
    onPickFolder: () -> Unit,
    onMenu: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, 0) }
    var novels by remember { mutableStateOf(LibraryCache.loadMedia(context, "novels")) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var scanToken by remember { mutableStateOf(0) }
    val tagsByItem = remember { mutableStateMapOf<String, List<String>>() }
    val authorByItem = remember { mutableStateMapOf<String, String>() }
    val viewsByItem = remember { mutableStateMapOf<String, Int>() }
    val scope = rememberCoroutineScope()
    var detailUri by rememberSaveable { mutableStateOf<String?>(null) }
    var readingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var authorSearch by remember { mutableStateOf<String?>(null) }

    fun tagsFor(item: MediaItem): List<String> = tagsByItem[item.key].orEmpty()

    fun authorFor(item: MediaItem): String = authorByItem[item.key].orEmpty()

    fun viewsFor(item: MediaItem): Int = viewsByItem[item.key] ?: 0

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

    fun bumpViews(item: MediaItem) {
        val value = viewsFor(item) + 1
        viewsByItem[item.key] = value
        prefs.edit().putInt("nviews_${item.key}", value).apply()
    }

    LaunchedEffect(folderUri, scanToken) {
        val uri = folderUri ?: return@LaunchedEffect
        // 缓存优先：切回小说分区时直接用上次的列表，不再整目录重扫。
        if (scanToken == 0 && novels.isNotEmpty() &&
            LibraryCache.folderOf(context, "novels") == uri.toString()
        ) {
            novels.forEach {
                tagsByItem[it.key] = readTags(prefs, it.uri)
                viewsByItem[it.key] = prefs.getInt("nviews_${it.key}", 0)
            }
            loading = false
            return@LaunchedEffect
        }
        loading = true
        message = null
        try {
            val found = withContext(Dispatchers.IO) { scanMediaFiles(context, uri, NOVEL_EXTENSIONS) }
            novels = found
            withContext(Dispatchers.IO) {
                LibraryCache.saveMedia(context, "novels", found)
                LibraryCache.saveFolder(context, "novels", uri)
            }
            tagsByItem.clear()
            authorByItem.clear()
            viewsByItem.clear()
            // 侧车元数据逐个都要遍历一次目录，放在主线程会让书架首屏卡住。
            val metas = withContext(Dispatchers.IO) {
                found.map { runCatching { MetaStore.read(context, it.uri, it.fileName) }.getOrNull() }
            }
            found.forEachIndexed { index, media ->
                tagsByItem[media.key] = readTags(prefs, media.uri)
                viewsByItem[media.key] = prefs.getInt("nviews_${media.key}", 0)
                val meta = metas.getOrNull(index)
                if (meta != null) {
                    if (meta.tags.isNotEmpty()) tagsByItem[media.key] = meta.tags
                    if (meta.author.isNotBlank()) authorByItem[media.key] = meta.author
                }
            }
            if (found.isEmpty()) message = "这个文件夹第一层没有 TXT 小说。"
        } catch (e: SecurityException) {
            novels = emptyList()
            tagsByItem.clear()
            message = "没有访问该文件夹的权限，请重新选择文件夹。"
        } catch (e: Exception) {
            novels = emptyList()
            tagsByItem.clear()
            message = "扫描失败：${e.message ?: "未知错误"}"
        } finally {
            loading = false
        }
    }

    val reading = novels.firstOrNull { it.key == readingKey }
    if (reading != null) {
        NovelReaderScreen(item = reading, onBack = { readingKey = null })
        return
    }

    val detail = novels.firstOrNull { it.uri.toString() == detailUri }
    if (detail != null) {
        // 章数：后台读一遍正文数章节标题，不阻塞界面。
        var chapterCount by remember(detail.key) { mutableStateOf<Int?>(null) }
        LaunchedEffect(detail.key) {
            chapterCount = withContext(Dispatchers.IO) {
                runCatching { countNovelChapters(context, detail) }.getOrNull()
            }
        }
        MediaDetailScreen(
            kind = MediaKind.NOVEL,
            item = detail,
            tags = tagsFor(detail),
            views = viewsFor(detail),
            chapterText = chapterCount?.takeIf { it > 0 }?.let { "共 $it 章" },
            author = authorFor(detail),
            onEditAuthor = { updateAuthor(detail, it) },
            onOpenAuthor = { authorName ->
                detailUri = null
                authorSearch = authorName
            },
            onBack = { detailUri = null },
            onStart = { readingKey = detail.key },
            onAddTag = { updateTags(detail, tagsFor(detail) + it) },
            onRemoveTag = { updateTags(detail, tagsFor(detail) - it) },
            onMenu = onMenu
        )
        return
    }

    MediaShelfScreen(
        kind = MediaKind.NOVEL,
        items = novels,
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
        viewsFor = ::viewsFor,
        authorFor = ::authorFor,
        searchRequest = authorSearch,
        onSearchRequestConsumed = { authorSearch = null },
        woodStyle = true
    )
}

/** 上下滑动的阅读页：底部细进度条 + 目录 + 设置。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NovelReaderScreen(item: MediaItem, onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, 0) }
    val scope = rememberCoroutineScope()
    val progressKey = "nline_${item.key}"

    var document by remember(item.key) { mutableStateOf<NovelDocument?>(null) }
    var failure by remember(item.key) { mutableStateOf<String?>(null) }
    var attempt by remember(item.key) { mutableIntStateOf(0) }
    var loaded by remember(item.key) { mutableStateOf(false) }
    // 默认 22sp / 1.8 倍行距。用 _v2 键：老设备里存着 18sp，只改默认值不会生效。
    var fontSize by remember(item.key) {
        val stored = if (prefs.contains("novel_font_size_v2")) {
            prefs.getFloat("novel_font_size_v2", 22f)
        } else {
            prefs.getFloat("novel_font_size", 22f)
        }
        mutableFloatStateOf(stored.coerceIn(14f, 30f))
    }
    var lineSpacing by remember(item.key) {
        val stored = if (prefs.contains("novel_line_spacing_v2")) {
            prefs.getFloat("novel_line_spacing_v2", 1.8f)
        } else {
            prefs.getFloat("novel_line_spacing", 1.8f)
        }
        mutableFloatStateOf(stored.coerceIn(1.2f, 2.6f))
    }
    var letterSpacing by remember(item.key) {
        mutableFloatStateOf(prefs.getFloat("novel_letter_spacing", 0f).coerceIn(0f, 6f))
    }
    var showControls by remember(item.key) { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var showToc by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var rangeStart by remember { mutableFloatStateOf(0f) }
    var rangeEnd by remember { mutableFloatStateOf(0f) }
    var searchResults by remember { mutableStateOf<List<Pair<Int, String>>>(emptyList()) }
    var searched by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }

    val listState = rememberLazyListState()
    val tocState = rememberLazyListState()

    LaunchedEffect(item.key, attempt) {
        failure = null
        document = null
        loaded = false
        try {
            // 详情页可能刚统计过章节，这里复用同一份解析结果，不再重复读全文。
            val parsed = loadNovelDocument(context, item)
            document = parsed
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message ?: "未知错误"
        }
    }

    BackHandler { onBack() }
    BackHandler(enabled = showToc) { showToc = false }
    BackHandler(enabled = showSearch) { showSearch = false }

    // 小说阅读页同样全屏沉浸，加载阶段也不显示系统栏。
    ImmersiveSystemBarsEffect(lightIconsAfterExit = false)

    val content = document
    if (content == null) {
        Box(Modifier.fillMaxSize().background(Color.White), contentAlignment = Alignment.Center) {
            if (failure == null) {
                CircularProgressIndicator()
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("无法打开小说：$failure", color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(16.dp))
                    Row {
                        Button(onClick = { attempt++ }, shape = RectangleShape) { Text("重试") }
                        Spacer(Modifier.width(12.dp))
                        OutlinedButton(onClick = onBack, shape = RectangleShape) { Text("返回") }
                    }
                }
            }
        }
        return
    }

    val lines = content.lines
    val chapters = content.chapters
    val chapterLines = remember(chapters) { chapters.map { it.first }.toSet() }

    // 搜索结果前面标出「在第几章」：有章节标题就用标题，纯文本文档没有章节则按 40 行一页折算。
    fun chapterIndexAt(line: Int): Int = chapters.indexOfLast { it.first <= line }

    fun chapterLabelAt(line: Int): String {
        if (chapters.isEmpty()) return "第 ${line / 40 + 1} 页"
        val index = chapterIndexAt(line)
        if (index < 0) return "开头"
        val title = chapters[index].second.trim()
        return if (title.isEmpty()) "第 ${index + 1} 章" else "第 ${index + 1} 章 · ${title.take(16)}"
    }

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            listState.scrollToItem(prefs.getInt(progressKey, 0).coerceIn(0, lines.lastIndex))
        }
    }
    DisposableEffect(item.key) {
        onDispose {
            if (loaded) prefs.edit().putInt(progressKey, listState.firstVisibleItemIndex).apply()
        }
    }

    val total = lines.size
    val currentIndex = if (total == 0) 0 else listState.firstVisibleItemIndex
    val sliderMax = (total - 1).coerceAtLeast(1).toFloat()
    val sliderValue = if (dragging) dragValue else currentIndex.toFloat()
    val percent = if (total <= 1) 100 else (currentIndex * 100 / (total - 1)).coerceIn(0, 100)

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.White)
            .pointerInput(Unit) {
                detectTapGestures { showControls = !showControls }
            }
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 28.dp),
            contentPadding = PaddingValues(top = 16.dp, bottom = 160.dp)
        ) {
            itemsIndexed(lines) { index, line ->
                val indented = if (index in chapterLines) line else "　　$line"
                Text(
                    indented,
                    fontSize = fontSize.sp,
                    lineHeight = (fontSize * lineSpacing).sp,
                    letterSpacing = letterSpacing.sp,
                    color = Color(0xFF1F1F1F),
                    modifier = Modifier.padding(vertical = 6.dp)
                )
            }
        }

        if (showControls) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color.White.copy(alpha = 0.96f))
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                }
                // 长按可选中、复制文件名。
                SelectionContainer(modifier = Modifier.weight(1f)) {
                    Text(
                        item.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.White.copy(alpha = 0.96f))
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ThinSlider(
                        value = sliderValue,
                        valueRange = 0f..sliderMax,
                        onValueChange = {
                            dragging = true
                            dragValue = it
                        },
                        onValueChangeFinished = {
                            val target = dragValue.roundToInt().coerceIn(0, lines.lastIndex.coerceAtLeast(0))
                            scope.launch { listState.scrollToItem(target) }
                            dragging = false
                        },
                        modifier = Modifier.weight(1f),
                        horizontalInset = gestureEdgeInset()
                    )
                    Spacer(Modifier.width(16.dp))
                    Text(
                        "$percent%",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { showToc = true }) {
                        Text("目录", fontSize = 18.sp)
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        // 打开搜索时，左滑块自动落在当前正在阅读的章节
                        val currentLine = listState.firstVisibleItemIndex
                        val position = chapters.indexOfLast { it.first <= currentLine }
                            .coerceAtLeast(0)
                        rangeStart = position.toFloat()
                        rangeEnd = (if (chapters.isEmpty()) 0 else chapters.lastIndex).toFloat()
                        searched = false
                        searchResults = emptyList()
                        showSearch = true
                    }) {
                        Text("搜索", fontSize = 18.sp)
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { showSettings = true }) {
                        Text("设置", fontSize = 18.sp)
                    }
                }
            }
        }

        // 目录：从左侧滑出的抽屉
        AnimatedVisibility(
            visible = showToc,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { showToc = false }
            )
        }
        AnimatedVisibility(
            visible = showToc,
            enter = slideInHorizontally(initialOffsetX = { -it }),
            exit = slideOutHorizontally(targetOffsetX = { -it }),
            modifier = Modifier.align(Alignment.CenterStart)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(340.dp),
                color = Color.White
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                ) {
                    Text(
                        "目录",
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    HorizontalDivider()
                    if (chapters.isEmpty()) {
                        Text(
                            "没有识别到章节",
                            modifier = Modifier.padding(20.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        // 打开目录时定位到正在阅读的章节
                        LaunchedEffect(showToc) {
                            if (showToc) {
                                val currentLine = listState.firstVisibleItemIndex
                                val position = chapters.indexOfLast { it.first <= currentLine }
                                    .coerceAtLeast(0)
                                tocState.scrollToItem(position)
                            }
                        }
                        LazyColumn(state = tocState, modifier = Modifier.weight(1f)) {
                            itemsIndexed(chapters) { listIndex, entry ->
                                val index = entry.first
                                val title = entry.second
                                val currentLine = listState.firstVisibleItemIndex
                                val nextStart = chapters.getOrNull(listIndex + 1)?.first ?: Int.MAX_VALUE
                                val isCurrent = index <= currentLine && nextStart > currentLine
                                TextButton(
                                    onClick = {
                                        showToc = false
                                        scope.launch { listState.scrollToItem(index) }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        title,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.fillMaxWidth(),
                                        color = if (isCurrent) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        fontWeight = if (isCurrent) {
                                            FontWeight.Bold
                                        } else {
                                            FontWeight.Normal
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val rangeChapters = remember(chapters) {
        if (chapters.isEmpty()) listOf(0 to "全文") else chapters
    }

    if (showSearch) {
        AlertDialog(
            onDismissRequest = { showSearch = false },
            title = { Text("搜索") },
            text = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            placeholder = { Text("关键词") }
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val keyword = query.trim()
                                searched = true
                                if (keyword.isEmpty()) {
                                    searchResults = emptyList()
                                } else {
                                    val lastIdx = rangeChapters.lastIndex
                                    val startIdx = rangeStart.roundToInt().coerceIn(0, lastIdx)
                                    val endIdx = rangeEnd.roundToInt().coerceIn(startIdx, lastIdx)
                                    val startLine = rangeChapters[startIdx].first
                                    val endLine = if (endIdx >= lastIdx) {
                                        lines.lastIndex
                                    } else {
                                        rangeChapters[endIdx + 1].first - 1
                                    }
                                    val found = mutableListOf<Pair<Int, String>>()
                                    for (i in startLine..endLine) {
                                        if (found.size >= 500) break
                                        val line = lines.getOrNull(i) ?: break
                                        if (line.contains(keyword, ignoreCase = true)) {
                                            found += i to line
                                        }
                                    }
                                    searchResults = found
                                }
                            },
                            shape = RectangleShape
                        ) { Text("搜索") }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("章节范围", style = MaterialTheme.typography.titleSmall)
                    RangeThinSlider(
                        value = rangeStart..rangeEnd.coerceAtLeast(rangeStart),
                        valueRange = 0f..rangeChapters.lastIndex.coerceAtLeast(1).toFloat(),
                        onValueChange = {
                            rangeStart = it.start
                            rangeEnd = it.endInclusive
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "第 ${rangeStart.roundToInt() + 1} 章 ～ 第 ${rangeEnd.roundToInt() + 1} 章（共 ${rangeChapters.size} 章）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (searched) {
                        Spacer(Modifier.height(8.dp))
                        if (searchResults.isEmpty()) {
                            Text(
                                "没有找到匹配内容",
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                "共 ${searchResults.size} 处，分布在第 ${chapterIndexAt(searchResults.first().first) + 1}–${chapterIndexAt(searchResults.last().first) + 1} 章",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            LazyColumn(Modifier.heightIn(max = 280.dp)) {
                                itemsIndexed(searchResults) { _, result ->
                                    TextButton(
                                        onClick = {
                                            showSearch = false
                                            scope.launch { listState.scrollToItem(result.first) }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(Modifier.fillMaxWidth()) {
                                            Text(
                                                chapterLabelAt(result.first),
                                                fontSize = 13.sp,
                                                // 章节标签用纯黑，跟下面的正文区分开。
                                                color = Color.Black,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                highlightSnippet(result.second, query.trim()),
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSearch = false }) { Text("关闭") }
            }
        )
    }

    if (showSettings) {
        Dialog(onDismissRequest = { showSettings = false }) {
            Surface(
                shape = RectangleShape,
                color = Color.White,
                tonalElevation = 8.dp
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp)
                ) {
                    Text("阅读设置", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(20.dp))

                    NovelSettingStepper(
                        label = "字号",
                        value = "${fontSize.toInt()} sp",
                        minusEnabled = fontSize > 14f,
                        plusEnabled = fontSize < 30f,
                        onMinus = {
                            val value = (fontSize - 1f).coerceAtLeast(14f)
                            fontSize = value
                            prefs.edit().putFloat("novel_font_size_v2", value).apply()
                        },
                        onPlus = {
                            val value = (fontSize + 1f).coerceAtMost(30f)
                            fontSize = value
                            prefs.edit().putFloat("novel_font_size_v2", value).apply()
                        }
                    )

                    Spacer(Modifier.height(18.dp))
                    NovelSettingStepper(
                        label = "行间距",
                        value = "%.1f 倍".format(lineSpacing),
                        minusEnabled = lineSpacing > 1.2f,
                        plusEnabled = lineSpacing < 2.6f,
                        onMinus = {
                            val value = (lineSpacing - 0.1f).coerceAtLeast(1.2f)
                            lineSpacing = value
                            prefs.edit().putFloat("novel_line_spacing_v2", value).apply()
                        },
                        onPlus = {
                            val value = (lineSpacing + 0.1f).coerceAtMost(2.6f)
                            lineSpacing = value
                            prefs.edit().putFloat("novel_line_spacing_v2", value).apply()
                        }
                    )

                    Spacer(Modifier.height(18.dp))
                    NovelSettingStepper(
                        label = "字间距",
                        value = "%.1f".format(letterSpacing),
                        minusEnabled = letterSpacing > 0f,
                        plusEnabled = letterSpacing < 6f,
                        onMinus = {
                            val value = (letterSpacing - 0.2f).coerceAtLeast(0f)
                            letterSpacing = value
                            prefs.edit().putFloat("novel_letter_spacing", value).apply()
                        },
                        onPlus = {
                            val value = (letterSpacing + 0.2f).coerceAtMost(6f)
                            letterSpacing = value
                            prefs.edit().putFloat("novel_letter_spacing", value).apply()
                        }
                    )

                    Spacer(Modifier.height(16.dp))
                    Text(
                        "翻页方式：上下滑动",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(20.dp))
                    Button(
                        onClick = { showSettings = false },
                        shape = RectangleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                    ) {
                        Text("关闭", fontSize = 18.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun NovelSettingStepper(
    label: String,
    value: String,
    minusEnabled: Boolean,
    plusEnabled: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit
) {
    Text(label, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedButton(
            onClick = onMinus,
            enabled = minusEnabled,
            shape = RectangleShape,
            modifier = Modifier.size(52.dp)
        ) { Text("−", fontSize = 24.sp) }
        Text(
            value,
            fontSize = 19.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        OutlinedButton(
            onClick = onPlus,
            enabled = plusEnabled,
            shape = RectangleShape,
            modifier = Modifier.size(52.dp)
        ) { Text("+", fontSize = 22.sp) }
    }
}

@Composable
private fun RangeThinSlider(
    value: ClosedFloatingPointRange<Float>,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (ClosedFloatingPointRange<Float>) -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = MaterialTheme.colorScheme.primary
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.001f)
    var active by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .height(56.dp)
    ) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val insetPx = with(density) { 8.dp.toPx() }
        val usablePx = (widthPx - insetPx * 2f).coerceAtLeast(1f)
        val startFraction = ((value.start - valueRange.start) / span).coerceIn(0f, 1f)
        val endFraction = ((value.endInclusive - valueRange.start) / span).coerceIn(0f, 1f)
        val startX = with(density) { (insetPx + usablePx * startFraction).toDp() }
        val endX = with(density) { (insetPx + usablePx * endFraction).toDp() }
        val trackWidth = with(density) { usablePx.toDp() }

        val curValue by rememberUpdatedState(value)
        val curStartFraction by rememberUpdatedState(startFraction)
        val curEndFraction by rememberUpdatedState(endFraction)
        val curInset by rememberUpdatedState(insetPx)
        val curUsable by rememberUpdatedState(usablePx)
        val curSpan by rememberUpdatedState(span)
        val curRangeStart by rememberUpdatedState(valueRange.start)

        fun valueAt(x: Float): Float =
            curRangeStart + ((x - curInset) / curUsable).coerceIn(0f, 1f) * curSpan

        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            val startPx = curInset + curUsable * curStartFraction
                            val endPx = curInset + curUsable * curEndFraction
                            active = if (abs(offset.x - startPx) <= abs(offset.x - endPx)) 0 else 1
                            val v = valueAt(offset.x)
                            val current = curValue
                            onValueChange(
                                if (active == 0) {
                                    v.coerceAtMost(current.endInclusive)..current.endInclusive
                                } else {
                                    current.start..v.coerceAtLeast(current.start)
                                }
                            )
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val v = valueAt(change.position.x)
                            val current = curValue
                            onValueChange(
                                if (active == 0) {
                                    v.coerceAtMost(current.endInclusive)..current.endInclusive
                                } else {
                                    current.start..v.coerceAtLeast(current.start)
                                }
                            )
                        }
                    )
                }
        )

        Box(
            Modifier
                .offset(x = 8.dp, y = 24.dp)
                .width(trackWidth)
                .height(2.dp)
                .background(accent.copy(alpha = 0.25f))
        )
        Box(
            Modifier
                .offset(x = startX, y = 24.dp)
                .width((endX - startX).coerceAtLeast(0.dp))
                .height(2.dp)
                .background(accent)
        )
        Box(
            Modifier
                .offset(x = startX - 8.dp, y = 17.dp)
                .size(16.dp)
                .clip(CircleShape)
                .background(accent)
        )
        Box(
            Modifier
                .offset(x = endX - 8.dp, y = 17.dp)
                .size(16.dp)
                .clip(CircleShape)
                .background(accent)
        )
        Text(
            "${(value.start + 1).roundToInt()}",
            modifier = Modifier.offset(x = startX - 8.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            "${(value.endInclusive + 1).roundToInt()}",
            modifier = Modifier.offset(x = endX - 8.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 搜索结果片段：以关键词为中心截取，关键词加下划线。 */
private fun highlightSnippet(line: String, keyword: String): AnnotatedString {
    if (keyword.isEmpty()) return AnnotatedString(line)
    val first = line.indexOf(keyword, ignoreCase = true)
    val start = if (first > 24) first - 24 else 0
    val end = (start + 110).coerceAtMost(line.length)
    val prefix = if (start > 0) "…" else ""
    val suffix = if (end < line.length) "…" else ""
    val snippet = prefix + line.substring(start, end) + suffix
    return buildAnnotatedString {
        append(snippet)
        var index = snippet.indexOf(keyword, ignoreCase = true)
        while (index >= 0) {
            addStyle(
                SpanStyle(textDecoration = TextDecoration.Underline),
                index,
                index + keyword.length
            )
            index = snippet.indexOf(keyword, ignoreCase = true, startIndex = index + keyword.length)
        }
    }
}

/** 数一下正文里有多少章节标题（规则与阅读器目录一致），结果按媒体缓存键复用。 */
internal suspend fun countNovelChapters(context: android.content.Context, item: MediaItem): Int {
    novelChapterCountCache[item.key]?.let { return it }
    // 与阅读器共用同一次解析：同一本书正在解析时不会重复读全文。
    return loadNovelDocument(context, item).chapters.size
}