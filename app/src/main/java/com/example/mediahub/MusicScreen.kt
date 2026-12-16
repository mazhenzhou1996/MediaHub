package com.example.mediahub

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MusicSection(
    folderUri: Uri?,
    onPickFolder: () -> Unit,
    onMenu: () -> Unit,
    playback: MusicPlayback,
    kind: MediaKind = MediaKind.MUSIC,
    cacheKey: String = "music",
    viewsPrefix: String = "mviews_",
    emptyMessage: String = "这个文件夹第一层没有音频文件。"
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, 0) }
    var tracks by remember { mutableStateOf(LibraryCache.loadMedia(context, cacheKey)) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var scanToken by remember { mutableStateOf(0) }
    val tagsByItem = remember { mutableStateMapOf<String, List<String>>() }
    val authorByItem = remember { mutableStateMapOf<String, String>() }
    val viewsByItem = remember { mutableStateMapOf<String, Int>() }
    val scope = rememberCoroutineScope()
    var detailUri by rememberSaveable { mutableStateOf<String?>(null) }
    var authorSearch by remember { mutableStateOf<String?>(null) }
    var sliding by remember { mutableStateOf(false) }
    var sliderValue by remember { mutableFloatStateOf(0f) }

    fun tagsFor(item: MediaItem): List<String> = tagsByItem[item.key].orEmpty()

    fun authorFor(item: MediaItem): String = authorByItem[item.key].orEmpty()

    fun viewsFor(item: MediaItem): Int = viewsByItem[item.key] ?: 0

    fun bumpViews(item: MediaItem) {
        val value = viewsFor(item) + 1
        viewsByItem[item.key] = value
        prefs.edit().putInt("$viewsPrefix${item.key}", value).apply()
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
        // 缓存优先：切回音乐分区时直接用上次的列表，不再整目录重扫。
        if (scanToken == 0 && tracks.isNotEmpty() &&
            LibraryCache.folderOf(context, cacheKey) == uri.toString()
        ) {
            tracks.forEach {
                tagsByItem[it.key] = readTags(prefs, it.uri)
                viewsByItem[it.key] = prefs.getInt("$viewsPrefix${it.key}", 0)
            }
            loading = false
            return@LaunchedEffect
        }
        loading = true
        message = null
        try {
            val found = withContext(Dispatchers.IO) { scanMediaFiles(context, uri, AUDIO_EXTENSIONS) }
            tracks = found
            withContext(Dispatchers.IO) {
                LibraryCache.saveMedia(context, cacheKey, found)
                LibraryCache.saveFolder(context, cacheKey, uri)
            }
            playback.updateQueue(found)
            tagsByItem.clear()
            authorByItem.clear()
            // 侧车元数据逐个都要遍历一次目录，放在主线程会让书架首屏卡住。
            val metas = withContext(Dispatchers.IO) {
                found.map { runCatching { MetaStore.read(context, it.uri, it.fileName) }.getOrNull() }
            }
            found.forEachIndexed { index, media ->
                tagsByItem[media.key] = readTags(prefs, media.uri)
                viewsByItem[media.key] = prefs.getInt("$viewsPrefix${media.key}", 0)
                val meta = metas.getOrNull(index)
                if (meta != null) {
                    if (meta.tags.isNotEmpty()) tagsByItem[media.key] = meta.tags
                    if (meta.author.isNotBlank()) authorByItem[media.key] = meta.author
                }
            }
            if (found.isEmpty()) message = emptyMessage
        } catch (e: SecurityException) {
            tracks = emptyList()
            tagsByItem.clear()
            message = "没有访问该文件夹的权限，请重新选择文件夹。"
        } catch (e: Exception) {
            tracks = emptyList()
            tagsByItem.clear()
            message = "扫描失败：${e.message ?: "未知错误"}"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(playback.playing, playback.prepared) {
        while (playback.prepared && playback.playing) {
            playback.refreshPosition()
            delay(500)
        }
    }

    val detail = tracks.firstOrNull { it.uri.toString() == detailUri }
    if (detail != null) {
        MediaDetailScreen(
            kind = kind,
            item = detail,
            tags = tagsFor(detail),
            views = viewsFor(detail),
            author = authorFor(detail),
            onEditAuthor = { updateAuthor(detail, it) },
            onOpenAuthor = { authorName ->
                detailUri = null
                authorSearch = authorName
            },
            onBack = { detailUri = null },
            onStart = {
                detailUri = null
                playback.play(detail)
            },
            onAddTag = { updateTags(detail, tagsFor(detail) + it) },
            onRemoveTag = { updateTags(detail, tagsFor(detail) - it) },
            onMenu = onMenu
        )
        return
    }

    MediaShelfScreen(
        kind = kind,
        items = tracks,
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
        topContent = {
            playback.track?.let { item ->
                MusicTopPlayer(
                    name = item.name,
                    playing = playback.playing,
                    positionMs = playback.positionMs,
                    durationMs = playback.durationMs,
                    sliding = sliding,
                    sliderValue = sliderValue,
                    onSliderChange = {
                        sliding = true
                        sliderValue = it
                    },
                    onSliderFinished = {
                        playback.seekTo(sliderValue.roundToInt())
                        sliding = false
                    },
                    onPrev = { playback.prev() },
                    onToggle = { playback.toggle() },
                    onNext = { playback.next() },
                    onClose = { playback.stop() }
                )
            }
        }
    )
}

/** 音乐页顶部的播放器：进度条可拖动，带上一首 / 暂停 / 下一首，右侧叉号退出播放。 */
@Composable
private fun MusicTopPlayer(
    name: String,
    playing: Boolean,
    positionMs: Int,
    durationMs: Int,
    sliding: Boolean,
    sliderValue: Float,
    onSliderChange: (Float) -> Unit,
    onSliderFinished: () -> Unit,
    onPrev: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit
) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.widthIn(max = 240.dp)
            )
            Spacer(Modifier.width(12.dp))
            Text(
                formatDuration(if (sliding) sliderValue.toLong() else positionMs.toLong()),
                style = MaterialTheme.typography.bodySmall
            )
            ThinSlider(
                value = if (sliding) sliderValue else positionMs.toFloat(),
                onValueChange = onSliderChange,
                onValueChangeFinished = onSliderFinished,
                valueRange = 0f..(durationMs.coerceAtLeast(1)).toFloat(),
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp)
            )
            Text(
                formatDuration(durationMs.toLong()),
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = onPrev,
                modifier = Modifier.semantics { contentDescription = "上一首" }
            ) {
                PrevTrackIcon(MaterialTheme.colorScheme.primary, Modifier.size(26.dp))
            }
            IconButton(onClick = onToggle) {
                if (playing) {
                    PauseBarsIcon(MaterialTheme.colorScheme.primary, Modifier.size(26.dp))
                } else {
                    PlayTriangleIcon(MaterialTheme.colorScheme.primary, Modifier.size(26.dp))
                }
            }
            IconButton(
                onClick = onNext,
                modifier = Modifier.semantics { contentDescription = "下一首" }
            ) {
                NextTrackIcon(MaterialTheme.colorScheme.primary, Modifier.size(26.dp))
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.semantics { contentDescription = "关闭播放器" }
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
