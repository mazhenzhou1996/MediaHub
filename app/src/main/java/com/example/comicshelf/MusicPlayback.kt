package com.example.comicshelf

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 全局音乐播放器：离开音乐页后继续播放，并在右下角显示小方块。
 * 播放器本身与页面无关，由 ComicShelfApp 持有。
 */
internal class MusicPlayback(
    private val context: Context,
    private val prefs: SharedPreferences
) {
    private var player: MediaPlayer? = null
    private var fd: ParcelFileDescriptor? = null

    var queue by mutableStateOf<List<MediaItem>>(emptyList())
        private set
    var track by mutableStateOf<MediaItem?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var prepared by mutableStateOf(false)
        private set
    var durationMs by mutableIntStateOf(0)
        private set
    var positionMs by mutableIntStateOf(0)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    val autoNext: Boolean
        get() = prefs.getBoolean("music_auto_next", true)

    fun updateQueue(items: List<MediaItem>) {
        queue = items
    }

    fun play(item: MediaItem, start: Boolean = true) {
        error = null
        prepared = false
        playing = false
        durationMs = 0
        positionMs = 0
        track = item
        prefs.edit().putString("mlast_track", item.uri.toString()).apply()

        runCatching { player?.reset() }
        runCatching { fd?.close() }
        fd = null

        val mp = player ?: MediaPlayer().also { player = it }
        val descriptor = runCatching {
            context.contentResolver.openFileDescriptor(item.uri, "r")
        }.getOrNull()
        if (descriptor == null) {
            error = "无法打开音频文件"
            return
        }
        fd = descriptor
        runCatching {
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
            mp.setDataSource(descriptor.fileDescriptor)
            mp.setOnPreparedListener { p ->
                durationMs = p.duration.coerceAtLeast(0)
                prepared = true
                if (start) {
                    runCatching { p.start() }
                    playing = true
                }
            }
            mp.setOnCompletionListener {
                playing = false
                positionMs = durationMs
                if (autoNext) next()
            }
            mp.setOnErrorListener { _, _, _ ->
                error = "无法播放：${item.fileName}"
                playing = false
                true
            }
            mp.prepareAsync()
        }.onFailure {
            error = "无法播放：${it.message ?: item.fileName}"
        }
    }

    fun toggle() {
        val mp = player ?: return
        if (!prepared) return
        if (playing) {
            runCatching { mp.pause() }
            playing = false
        } else {
            runCatching { mp.start() }
            playing = true
        }
    }

    fun pause() {
        if (!playing) return
        runCatching { player?.pause() }
        playing = false
    }

    fun seekTo(ms: Int) {
        runCatching { player?.seekTo(ms) }
        positionMs = ms
    }

    fun next() = step(1)

    fun prev() = step(-1)

    private fun step(delta: Int) {
        val list = queue
        if (list.isEmpty()) return
        val current = track
        val index = list.indexOfFirst { it.uri.toString() == current?.uri?.toString() }
        val target = if (index < 0) 0 else (index + delta + list.size) % list.size
        play(list[target], start = true)
    }

    /** 点叉号：停止并释放，小方块消失。 */
    fun stop() {
        runCatching { player?.stop() }
        runCatching { player?.reset() }
        runCatching { fd?.close() }
        fd = null
        playing = false
        prepared = false
        durationMs = 0
        positionMs = 0
        track = null
    }

    fun refreshPosition() {
        if (prepared) {
            positionMs = runCatching { player?.currentPosition ?: positionMs }.getOrDefault(positionMs)
        }
    }

    fun release() {
        runCatching { player?.release() }
        runCatching { fd?.close() }
        player = null
        fd = null
    }
}

/**
 * 右下角的悬浮播放器：收起时是一个小方块，点击展开为「暂停 + 叉号」两个按钮。
 */
@Composable
internal fun MusicFloatingPlayer(
    playback: MusicPlayback,
    expanded: Boolean,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier
) {
    val item = playback.track ?: return

    if (!expanded) {
        Box(
            modifier
                .size(56.dp)
                .background(MaterialTheme.colorScheme.primary)
                .clickable(onClick = onExpand),
            contentAlignment = Alignment.Center
        ) {
            // 收起状态：显示向左箭头，点击展开完整播放控制。
            PrevTrackIcon(Color.White, Modifier.size(26.dp))
        }
    } else {
        var sliding by remember(item.uri) { mutableStateOf(false) }
        var sliderValue by remember(item.uri) { mutableFloatStateOf(0f) }

        Surface(
            modifier = modifier,
            color = MaterialTheme.colorScheme.surfaceVariant,
            shadowElevation = 6.dp
        ) {
            Column(
                Modifier
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .widthIn(min = 420.dp, max = 560.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 最左侧向右箭头：点击缩回小方块。
                    IconButton(onClick = onCollapse) {
                        NextTrackIcon(MaterialTheme.colorScheme.primary, Modifier.size(24.dp))
                    }
                    Text(
                        item.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        formatDuration(
                            (if (sliding) sliderValue.toLong() else playback.positionMs.toLong())
                        ) + " / " + formatDuration(playback.durationMs.toLong()),
                        style = MaterialTheme.typography.bodySmall
                    )
                    IconButton(onClick = { playback.toggle() }) {
                        if (playback.playing) {
                            PauseBarsIcon(MaterialTheme.colorScheme.primary, Modifier.size(24.dp))
                        } else {
                            PlayTriangleIcon(MaterialTheme.colorScheme.primary, Modifier.size(24.dp))
                        }
                    }
                    IconButton(onClick = { playback.stop() }) {
                        Icon(Icons.Default.Close, contentDescription = "退出播放")
                    }
                }
                // 拖动选择播放位置。
                ThinSlider(
                    value = if (sliding) sliderValue else playback.positionMs.toFloat(),
                    onValueChange = {
                        sliding = true
                        sliderValue = it
                    },
                    onValueChangeFinished = {
                        playback.seekTo(sliderValue.roundToInt())
                        sliding = false
                    },
                    valueRange = 0f..(playback.durationMs.coerceAtLeast(1)).toFloat(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
