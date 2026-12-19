package com.example.mediahub

import android.content.Context
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File
import java.security.MessageDigest

internal const val KEY_FOLDER_URI_VIDEO = "folder_uri_video"
internal const val KEY_FOLDER_URI_ANIME = "folder_uri_anime"
internal const val KEY_FOLDER_URI_TV = "folder_uri_tv"
internal const val KEY_FOLDER_URI_NOVEL = "folder_uri_novel"
internal const val KEY_FOLDER_URI_MUSIC = "folder_uri_music"
internal const val KEY_FOLDER_URI_AUDIOBOOK = "folder_uri_audiobook"
internal const val KEY_FOLDER_URI_ASMR = "folder_uri_asmr"

internal val VIDEO_EXTENSIONS = setOf(
    "mp4", "mkv", "avi", "mov", "webm", "m4v", "3gp", "ts", "flv", "wmv", "rmvb"
)

internal val AUDIO_EXTENSIONS = setOf(
    "mp3", "m4a", "flac", "wav", "ogg", "aac", "opus", "wma", "ape"
)

internal val NOVEL_EXTENSIONS = setOf("txt", "log", "md")

/** 视频/音乐/小说共用的文件条目。 */
data class MediaItem(
    val uri: Uri,
    val name: String,
    val fileName: String,
    val size: Long,
    val lastModified: Long
) {
    // 路径 + 大小 + 修改时间：文件被替换后缓存和进度会自动失效。
    val key: String by lazy {
        val raw = "${canonicalComicId(uri)}|$size|$lastModified"
        MessageDigest.getInstance("MD5")
            .digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}

/** 只扫描所选文件夹第一层的指定扩展名文件。 */
internal fun scanMediaFiles(context: Context, treeUri: Uri, extensions: Set<String>): List<MediaItem> {
    val found = mutableListOf<MediaItem>()
    val treeId = DocumentsContract.getTreeDocumentId(treeUri)
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
    context.contentResolver.query(
        childrenUri,
        arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        ),
        null,
        null,
        null
    )?.use { cursor ->
        val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
        val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
        val modifiedCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        if (idCol < 0 || nameCol < 0) return emptyList()

        while (cursor.moveToNext()) {
            val docId = cursor.getString(idCol) ?: continue
            val fileName = cursor.getString(nameCol) ?: continue
            val mime = if (mimeCol >= 0) cursor.getString(mimeCol) ?: "" else ""
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
            val ext = fileName.substringAfterLast('.', "").lowercase()
            if (ext !in extensions) continue

            val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
            val modified = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) cursor.getLong(modifiedCol) else 0L
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            found += MediaItem(
                uri = uri,
                name = fileName.substringBeforeLast('.').ifBlank { fileName },
                fileName = fileName,
                size = size,
                lastModified = modified
            )
        }
    }
    return found.sortedBy { it.name.lowercase() }
}

internal fun mediaCoverDir(context: Context): File = File(context.cacheDir, "media/video")

internal fun videoCoverFile(context: Context, item: MediaItem): File =
    File(mediaCoverDir(context), "${item.key}.img")

/** 取视频第一帧作为封面（小图，按需生成）。 */
internal fun ensureVideoCover(context: Context, item: MediaItem): Boolean {
    val target = videoCoverFile(context, item)
    if (target.isFile && target.length() > 0L) return true
    target.parentFile?.mkdirs()
    val retriever = MediaMetadataRetriever()
    val descriptor = runCatching {
        context.contentResolver.openFileDescriptor(item.uri, "r")
    }.getOrNull() ?: return false
    try {
        retriever.setDataSource(descriptor.fileDescriptor)
        val frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.frameAtTime
            ?: return false
        val width = 360
        val height = (frame.height.toFloat() * width / frame.width).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(frame, width, height, true)
        target.outputStream().use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 85, out) }
        return true
    } catch (_: Exception) {
        return false
    } finally {
        runCatching { retriever.release() }
        runCatching { descriptor.close() }
    }
}

/** 把视频当前位置的画面存为封面。 */
internal fun setVideoCover(context: Context, item: MediaItem, positionMs: Int): Boolean {
    val target = videoCoverFile(context, item)
    target.parentFile?.mkdirs()
    val retriever = MediaMetadataRetriever()
    val descriptor = runCatching {
        context.contentResolver.openFileDescriptor(item.uri, "r")
    }.getOrNull() ?: return false
    return try {
        retriever.setDataSource(descriptor.fileDescriptor)
        val frame = retriever.getFrameAtTime(
            positionMs * 1000L,
            MediaMetadataRetriever.OPTION_CLOSEST
        ) ?: retriever.frameAtTime ?: return false
        val width = 360
        val height = (frame.height.toFloat() * width / frame.width).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(frame, width, height, true)
        target.outputStream().use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 88, out) }
        true
    } catch (_: Exception) {
        false
    } finally {
        runCatching { retriever.release() }
        runCatching { descriptor.close() }
    }
}

internal fun pruneVideoCovers(context: Context, keepKeys: Set<String>) {    mediaCoverDir(context).listFiles()?.forEach { file ->
        if (file.name.substringBeforeLast('.') !in keepKeys) file.delete()
    }
}

/** 读取图片文件的宽高比（宽/高），失败返回 null。 */
internal fun bitmapAspect(file: File): Float? {
    if (!file.isFile) return null
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    val width = options.outWidth
    val height = options.outHeight
    return if (width > 0 && height > 0) width.toFloat() / height else null
}

/** 读取视频/音频时长（毫秒），失败返回 null。 */
internal fun probeMediaDuration(context: Context, item: MediaItem): Long? {
    val retriever = MediaMetadataRetriever()
    val descriptor = runCatching {
        context.contentResolver.openFileDescriptor(item.uri, "r")
    }.getOrNull() ?: return null
    return try {
        retriever.setDataSource(descriptor.fileDescriptor)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
    } catch (_: Exception) {
        null
    } finally {
        runCatching { retriever.release() }
        runCatching { descriptor.close() }
    }
}

/** 读取小说文本，自动识别 UTF-8 / GBK 编码。 */
internal fun loadNovelText(context: Context, item: MediaItem): String {
    val bytes = context.contentResolver.openInputStream(item.uri)?.use { it.readBytes() }
        ?: throw IllegalStateException("无法打开文件")
    return decodeNovelBytes(bytes)
}

private fun decodeNovelBytes(bytes: ByteArray): String {
    if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
        return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
    }
    if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    }
    if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    }
    val utf8 = String(bytes, Charsets.UTF_8)
    if (!utf8.contains('\uFFFD')) return utf8
    return runCatching { String(bytes, charset("GBK")) }.getOrDefault(utf8)
}

internal fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

internal fun formatDuration(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}

/** 视频封面右上角的时长：超过 1 小时显示 时:分:秒。 */
internal fun formatDurationLabel(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return if (total >= 3600) {
        "%d:%02d:%02d".format(total / 3600, (total % 3600) / 60, total % 60)
    } else {
        "%d:%02d".format(total / 60, total % 60)
    }
}

/** 播放三角形图标（不依赖 material-icons 扩展包）。 */
@Composable
internal fun PlayTriangleIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val path = Path().apply {
            moveTo(size.width * 0.22f, size.height * 0.12f)
            lineTo(size.width * 0.22f, size.height * 0.88f)
            lineTo(size.width * 0.88f, size.height * 0.5f)
            close()
        }
        drawPath(path, tint)
    }
}

/** 暂停双竖条图标。 */
@Composable
internal fun PauseBarsIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val barWidth = size.width * 0.26f
        val radius = CornerRadius(barWidth * 0.3f)
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.16f, size.height * 0.12f),
            size = Size(barWidth, size.height * 0.76f),
            cornerRadius = radius
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.58f, size.height * 0.12f),
            size = Size(barWidth, size.height * 0.76f),
            cornerRadius = radius
        )
    }
}

/** 上一首图标：向左的单箭头。 */
@Composable
internal fun PrevTrackIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val stroke = size.width * 0.16f
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.70f, h * 0.18f)
            lineTo(w * 0.30f, h * 0.5f)
            lineTo(w * 0.70f, h * 0.82f)
        }
        drawPath(
            path = path,
            color = tint,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

/** 下一首图标：向右的单箭头。 */
@Composable
internal fun NextTrackIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val stroke = size.width * 0.16f
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.30f, h * 0.18f)
            lineTo(w * 0.70f, h * 0.5f)
            lineTo(w * 0.30f, h * 0.82f)
        }
        drawPath(
            path = path,
            color = tint,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

/** 手势导航（左右边缘返回手势）下，可交互控件需要让出的左右边距。 */
@Composable
internal fun gestureEdgeInset(): Dp {
    val context = LocalContext.current
    val gestureNavigation = remember {
        runCatching {
            android.provider.Settings.Secure.getInt(
                context.contentResolver, "navigation_mode", 0
            ) == 2
        }.getOrDefault(false)
    }
    return if (gestureNavigation) 40.dp else 8.dp
}

/** 细进度条：2dp 轨道 + 居中的圆形滑块。 */
@Composable
internal fun ThinSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    thumbSize: Dp = 20.dp,
    horizontalInset: Dp = 0.dp
) {
    val accent = color
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.001f)
    val curStart by rememberUpdatedState(valueRange.start)
    val curSpan by rememberUpdatedState(span)

    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            // 触摸区域至少 48dp 高，滑块视觉尺寸不变，但更容易按住后连续拖动。
            .height((thumbSize + 12.dp).coerceAtLeast(48.dp))
            .padding(horizontal = horizontalInset)
    ) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
        val thumbCenter = maxWidth * fraction

        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            onValueChange(
                                curStart + (offset.x / widthPx).coerceIn(0f, 1f) * curSpan
                            )
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            onValueChange(
                                curStart + (change.position.x / widthPx).coerceIn(0f, 1f) * curSpan
                            )
                        },
                        onDragEnd = { onValueChangeFinished() },
                        onDragCancel = { onValueChangeFinished() }
                    )
                }
        )
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth()
                .height(2.dp)
                .background(accent.copy(alpha = 0.25f))
        )
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth(fraction)
                .height(2.dp)
                .background(accent)
        )
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .offset(
                    x = (thumbCenter - thumbSize / 2)
                        .coerceIn(0.dp, (maxWidth - thumbSize).coerceAtLeast(0.dp))
                )
                .size(thumbSize)
                .clip(CircleShape)
                .background(accent)
                .border(2.dp, Color.White.copy(alpha = 0.85f), CircleShape)
        )
    }
}

/** 旋转图标：圆弧 + 箭头。 */
@Composable
internal fun RotateIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val stroke = size.width * 0.12f
        val radius = size.width * 0.30f
        val cx = size.width / 2f
        val cy = size.height / 2f
        drawArc(
            color = tint,
            startAngle = 40f,
            sweepAngle = 280f,
            useCenter = false,
            topLeft = Offset(cx - radius, cy - radius),
            size = Size(radius * 2f, radius * 2f),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        val angle = Math.toRadians(40.0)
        val ax = cx + radius * kotlin.math.cos(angle).toFloat()
        val ay = cy + radius * kotlin.math.sin(angle).toFloat()
        val head = size.width * 0.12f
        val path = Path().apply {
            moveTo(ax + head * 0.5f, ay - head)
            lineTo(ax + head * 0.5f, ay + head)
            lineTo(ax - head, ay)
            close()
        }
        drawPath(path, tint)
    }
}

/** 把播放器抓到的当前帧压成封面小图（AVI/WMV 取不到帧时兜底）。 */
internal fun saveVideoCoverFromBitmap(context: Context, item: MediaItem, frame: Bitmap): Boolean {
    return runCatching {
        val width = 360
        val height = (frame.height.toFloat() * width / frame.width).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(frame, width, height, true)
        val target = videoCoverFile(context, item)
        target.parentFile?.mkdirs()
        target.outputStream().use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 85, out) }
        if (scaled !== frame) scaled.recycle()
        target.isFile && target.length() > 0L
    }.getOrDefault(false)
}