package com.example.mediahub

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlin.concurrent.withLock

internal const val PREFS_NAME = "comic_shelf"
internal const val KEY_FOLDER_URI = "folder_uri"
internal const val ALL_TAGS = "全部"

private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp")
private val INVALID_FILE_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")
private val NATURAL_CHUNKS = Regex("\\d+|\\D+")

/** 单页解压上限，防止 ZIP 炸弹把缓存撑爆。 */
private const val MAX_PAGE_BYTES = 120L * 1024 * 1024

/** 中央目录最多读 32MB，正常漫画远小于此。 */
private const val MAX_CENTRAL_DIR_BYTES = 32L * 1024 * 1024

/** 同时读取 ZIP 生成封面的上限，避免大量卡片同时打开文件流。 */
private val coverSemaphore = Semaphore(3)

/** 一本漫画。路径、大小和修改时间一起构成缓存键，文件被替换时会自动重建缓存。 */
data class Comic(val uri: Uri, val name: String, val size: Long, val lastModified: Long = 0L, val fileName: String = "$name.zip") {
    // 用归一化后的文件标识做缓存键：同一文件从「下载」或「内部存储」进入都命中同一份缓存。
    val key: String
        get() = "${canonicalComicId(uri).hashCode()}_${size.coerceAtLeast(0)}_${lastModified.coerceAtLeast(0)}"
}

/**
 * 同一文件可能经不同入口选择（下载、内部存储等），系统返回的文档 ID 不同，
 * 但都指向同一个路径。这里统一成路径字符串，用于标签、阅读进度和缓存。
 */
internal fun canonicalComicId(uri: Uri): String = runCatching {
    val docId = DocumentsContract.getDocumentId(uri)
    when {
        docId.startsWith("raw:") -> docId.removePrefix("raw:")
        docId.startsWith("primary:") -> "/storage/emulated/0/" + docId.removePrefix("primary:")
        else -> docId
    }
}.getOrDefault(uri.toString())

/** 把旧版本按键（完整 URI）保存的标签和阅读进度迁移到归一化键，避免换入口后丢失。 */
internal fun migrateLegacyKeys(prefs: SharedPreferences) {
    val editor = prefs.edit()
    var changed = false
    prefs.all.forEach { (key, value) ->
        val prefix = when {
            key.startsWith("tags_") -> "tags_"
            key.startsWith("progress_") -> "progress_"
            else -> return@forEach
        }
        val raw = key.removePrefix(prefix)
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return@forEach
        val canonical = canonicalComicId(uri)
        if (canonical == raw) return@forEach
        val newKey = prefix + canonical
        if (!prefs.contains(newKey)) {
            when (value) {
                is String -> editor.putString(newKey, value)
                is Int -> editor.putInt(newKey, value)
                is Long -> editor.putLong(newKey, value)
                else -> {}
            }
        }
        editor.remove(key)
        changed = true
    }
    if (changed) editor.apply()
}

internal fun progressKey(uri: Uri): String = "progress_${canonicalComicId(uri)}"

/**
 * ZIP 中的一页。
 * - [entry] 不为空时表示还没解压，真正显示时再按需解压到 [file]，缓存的页面文件被清理后也能重建。
 * - [zipName] 是 ZIP 内的稳定路径，用于生成页表清单，判断缓存是否对应当前来源。
 */
internal data class ComicPage(
    val name: String,
    val file: File,
    val entry: ZipPage? = null,
    val zipName: String = name
)

/** 页面的数据来源：优先直接随机读原始文件，读不了时使用受预算管理的本地 ZIP 副本。 */
internal sealed class ComicArchive {
    data class FromUri(val uri: Uri) : ComicArchive()
    data class FromFile(val file: File) : ComicArchive()
}

/**
 * 一本书的完整页表。
 * [archive] 为空表示原始来源和本地副本都不可用，此时只能展示已缓存的页，缺页需要重新接入来源。
 * [complete] 为 true 表示页数来自 ZIP 中央目录或已验证的页表清单，而不是按需缓存里的若干页。
 */
internal data class ComicPages(
    val pages: List<ComicPage>,
    val archive: ComicArchive?,
    val complete: Boolean
)

/** 页表清单：记录来源版本、总页数和稳定页面标识，避免把部分缓存当成整本。 */
internal data class PageManifest(
    val sourceKey: String,
    val names: List<String>,
    val complete: Boolean
)

internal fun coverFile(context: Context, comic: Comic): File =
    File(File(cacheRoot(context), "covers"), "${comic.key}.img")

/**
 * 书架专用小缩略图（长边 [THUMB_MAX_SIDE] 像素的 JPEG，约几十 KB）。
 * 书架格子只需要 ~520px 高的图，直接用原图（常见 4400×3000、7MB+）解码会拖慢滑动。
 */
internal fun thumbFile(context: Context, comic: Comic): File =
    File(File(cacheRoot(context), "covers"), "${comic.key}.thumb.jpg")

private const val THUMB_MAX_SIDE = 560
private const val THUMB_QUALITY = 84
private val thumbSemaphore = Semaphore(2)
private val thumbLocks = Array(32) { ReentrantLock() }

/**
 * 按需生成书架缩略图；已是最新则直接返回。
 * 返回可显示的缩略图文件；生成失败（如格式不支持）返回 null，由调用方回退到原封面。
 * 调用方需放在 IO 线程。
 */
internal suspend fun ensureThumb(context: Context, comic: Comic): File? {
    val thumb = thumbFile(context, comic)
    val cover = coverFile(context, comic)
    fun fresh(): Boolean = thumb.isFile && thumb.length() > 0L &&
        (!cover.isFile || thumb.lastModified() >= cover.lastModified())
    if (fresh()) return thumb
    if (!(cover.isFile && cover.length() > 0L)) return null
    val lock = thumbLocks[(thumb.absolutePath.hashCode() and Int.MAX_VALUE) % thumbLocks.size]
    return thumbSemaphore.withPermit {
        lock.withLock {
            if (fresh()) return@withLock thumb
            if (runCatching { writeThumbnail(cover, thumb) }.getOrDefault(false) && fresh()) thumb else null
        }
    }
}

/** 把原封面解码缩到长边 [THUMB_MAX_SIDE] 再压成 JPEG；比原图小约两个数量级，解码开销也跟着降下来。 */
private fun writeThumbnail(src: File, dst: File): Boolean {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(src.absolutePath, bounds)
    val w = bounds.outWidth
    val h = bounds.outHeight
    if (w <= 0 || h <= 0) return false
    dst.parentFile?.mkdirs()
    val temp = File.createTempFile("thumb-", ".tmp", dst.parentFile)
    try {
        val maxSide = maxOf(w, h)
        if (maxSide <= THUMB_MAX_SIDE) {
            // 本来就是小图，直接复制，不用重新编码。
            src.copyTo(temp, overwrite = true)
        } else {
            var sample = 1
            while (maxSide / (sample * 2) >= THUMB_MAX_SIDE) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeFile(src.absolutePath, opts) ?: return false
            val scale = THUMB_MAX_SIDE.toFloat() / maxSide
            val tw = (w * scale).toInt().coerceAtLeast(1)
            val th = (h * scale).toInt().coerceAtLeast(1)
            val scaled = if (decoded.width == tw && decoded.height == th) decoded
            else Bitmap.createScaledBitmap(decoded, tw, th, true)
            try {
                temp.outputStream().use { out ->
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, out)) {
                        throw IOException("缩略图编码失败")
                    }
                }
            } finally {
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
            }
        }
        publishTempFile(temp, dst)
        return true
    } catch (_: Exception) {
        temp.delete()
        return false
    } finally {
        if (temp.exists()) temp.delete()
    }
}

/** 将当前阅读页设为封面（覆盖缓存封面文件）。 */
internal fun setComicCover(context: Context, comic: Comic, page: ComicPage): Boolean {
    val source = page.file
    if (!(source.isFile && source.length() > 0L)) return false
    val target = coverFile(context, comic)
    target.parentFile?.mkdirs()
    val temp = File(target.parentFile, ".tmp")
    return try {
        source.copyTo(temp, overwrite = true)
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        // 封面换过了，旧缩略图作废，下次显示书架时按新封面重建。
        runCatching { thumbFile(context, comic).delete() }
        true
    } catch (_: Exception) {
        temp.delete()
        false
    }
}

/** 只扫描所选文件夹第一层的 .zip 文件。 */
internal fun scanZipFiles(context: Context, treeUri: Uri): List<Comic> {
    val found = mutableListOf<Comic>()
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
            val name = cursor.getString(nameCol) ?: continue
            val mime = if (mimeCol >= 0) cursor.getString(mimeCol) ?: "" else ""
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
            if (!name.endsWith(".zip", ignoreCase = true) && !mime.contains("zip", ignoreCase = true)) continue

            val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
            val modified = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) cursor.getLong(modifiedCol) else 0L
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            found += Comic(uri, name.substringBeforeLast('.'), size, modified, name)
        }
    }
    // 按自然顺序排序：第1部、第2部、…、第10部（普通字典序会把第10部排到第2部前面）。
    return found.sortedWith(compareBy { naturalKey(it.name) })
}

/** 书架上的一项：单本漫画，或名称相同/相似的多部合集。 */
data class ComicGroup(val key: String, val name: String, val comics: List<Comic>) {
    val first: Comic get() = comics.first()
    val isCollection: Boolean get() = comics.size > 1
}

// 常见的分册标记：第1部 / 第 2 卷 / 第三册 / 第10话 / Vol.3 / Part 2 / (1) / 结尾的 01。
private val VOLUME_CN = Regex("""第\s*[0-9零一二三四五六七八九十百千两]+\s*[部卷册集话話期篇]""")
private val VOLUME_WORD = Regex("""(?i)\b(?:vol(?:ume)?|book|part)\s*[0-9]+\b""")
private val BRACKET_NUMBER = Regex("""[（(\[【]\s*[0-9]{1,4}\s*[）)\]】]""")
private val TRAILING_NUMBER = Regex("""[\s_\-·.]+[0-9]{1,4}$""")
private val LEADING_TAG = Regex("""^(\[[^\]]*\]|【[^】]*】)[\s_\-·]*""")
private val EDGE_SEPARATORS = Regex("""^[\s_\-·.,，、]+|[\s_\-·.,，、]+$""")
private val MID_SEPARATORS = Regex("""[\s_\-·.,，、]+""")

/** 只有编号的名称（第1部、Vol.3、01）也归为同一合集。 */
private const val NUMBERED_KEY = "\u0000numbered"

/** 去掉分册编号后用于判断是否同一系列。 */
private fun groupingKey(name: String): String {
    var text = name.lowercase()
    // 去掉开头的「[作者]」「【标签】」前缀，便于同名系列合并
    text = LEADING_TAG.replace(text, "")
    text = VOLUME_CN.replace(text, "")
    text = VOLUME_WORD.replace(text, "")
    text = BRACKET_NUMBER.replace(text, "")
    text = TRAILING_NUMBER.replace(text, "")
    text = MID_SEPARATORS.replace(text, "")
    var base = EDGE_SEPARATORS.replace(text, "")
    // 「淫母日记4 纯爱篇」这类：取第一个数字之前的部分作为系列名
    if (base.isNotBlank() && base.any { it.isDigit() }) {
        val digitIndex = base.indexOfFirst { it.isDigit() }
        if (digitIndex > 0) {
            val prefix = EDGE_SEPARATORS.replace(base.substring(0, digitIndex), "")
            if (prefix.length >= 2) base = prefix
        }
    }
    return base.ifBlank { NUMBERED_KEY }
}

/** 合集在书架上显示的名称：取第一部的名字，去掉分册编号。 */
private fun collectionName(name: String): String {
    var text = name
    text = LEADING_TAG.replace(text, "")
    text = VOLUME_CN.replace(text, "")
    text = VOLUME_WORD.replace(text, "")
    text = BRACKET_NUMBER.replace(text, "")
    text = TRAILING_NUMBER.replace(text, "")
    var cleaned = EDGE_SEPARATORS.replace(text, "")
    // 与分组规则保持一致：取第一个数字前的系列名
    val digitIndex = cleaned.indexOfFirst { it.isDigit() }
    if (digitIndex > 0) {
        val prefix = EDGE_SEPARATORS.replace(cleaned.substring(0, digitIndex), "")
        if (prefix.length >= 2) cleaned = prefix
    }
    return cleaned.ifBlank { "合集" }
}

private fun similarKeys(a: String, b: String): Boolean {
    if (a.isEmpty() || b.isEmpty()) return false
    val minLength = minOf(a.length, b.length)
    if (minLength < 3) return false
    if (a.startsWith(b) || b.startsWith(a)) return true
    if (minLength < 4) return false
    val maxLength = maxOf(a.length, b.length)
    return 1.0 - levenshtein(a, b).toDouble() / maxLength >= 0.85
}

private fun levenshtein(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(current[j - 1] + 1, previous[j] + 1, previous[j - 1] + cost)
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous[b.length]
}

/** 把名称相同或大部分相似的 ZIP 合并成一个合集（保持书架的排列顺序）。 */
internal fun groupComics(comics: List<Comic>): List<ComicGroup> {
    val keys = mutableListOf<String>()
    val buckets = mutableListOf<MutableList<Comic>>()
    comics.forEach { comic ->
        val key = groupingKey(comic.name)
        val index = keys.indexOfFirst { it == key || similarKeys(it, key) }
        if (index >= 0) {
            buckets[index] += comic
        } else {
            keys += key
            buckets += mutableListOf(comic)
        }
    }
    return keys.mapIndexed { index, key ->
        val members = buckets[index]
        ComicGroup(key, collectionName(members.first().name), members)
    }
}

/** 视频/动漫书架上的一项：单个文件，或名称相同/相似的多部合集。 */
data class MediaGroup(val key: String, val name: String, val items: List<MediaItem>) {
    val first: MediaItem get() = items.first()
    val isCollection: Boolean get() = items.size > 1
}

/** 把名称相同或相似的视频/动漫合并成一个合集（保持书架排列顺序）。 */
internal fun groupMedia(items: List<MediaItem>): List<MediaGroup> {
    val keys = mutableListOf<String>()
    val buckets = mutableListOf<MutableList<MediaItem>>()
    items.forEach { item ->
        val key = groupingKey(item.name)
        val index = keys.indexOfFirst { it == key || similarKeys(it, key) }
        if (index >= 0) {
            buckets[index] += item
        } else {
            keys += key
            buckets += mutableListOf(item)
        }
    }
    return keys.mapIndexed { index, key ->
        val members = buckets[index]
        MediaGroup(key, collectionName(members.first().name), members)
    }
}

/** 生成封面（缓存里已有则跳过），并顺带生成书架用的小缩略图。直接流式读取 ZIP，不会把整本漫画复制到缓存。 */
internal suspend fun ensureCover(context: Context, comic: Comic) {
    probeComic(context, comic)
    ensureThumb(context, comic)
}

/**
 * 探测页数并生成封面。优先读 ZIP 尾部的中央目录：大文件、多页漫画也只需读几十 KB，
 * 不再整本流式扫描。中央目录不可用时才退回逐条流式读取。
 * 调用方应放在 IO 线程。
 */
internal suspend fun probeComic(context: Context, comic: Comic): Int? {
    val cover = coverFile(context, comic)
    val countFile = File(cover.parentFile, "${comic.key}.count")

    fun readCount(): Int? = countFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()

    if (cover.length() > 0L) {
        readCount()?.let { return it }
    }

    return coverSemaphore.withPermit {
        if (cover.length() > 0L) {
            readCount()?.let { return@withPermit it }
        }

        cover.parentFile?.mkdirs()
        val pages = runCatching { readZipPages(context, comic) }.getOrNull()
        if (!pages.isNullOrEmpty()) {
            if (cover.length() <= 0L) {
                runCatching { extractZipPage(context, ComicArchive.FromUri(comic.uri), pages.first(), cover) }
            }
            countFile.writeText(pages.size.toString())
            return@withPermit pages.size
        }

        probeByStream(context, comic, cover, countFile)
    }
}

/** 兜底探测：中央目录解析失败时逐条流式读取整个 ZIP（老做法，较慢）。 */
private fun probeByStream(context: Context, comic: Comic, cover: File, countFile: File): Int? {
    val temp = File(cover.parentFile, "${cover.name}.tmp")
    var count = 0
    try {
        val input = context.contentResolver.openInputStream(comic.uri)
            ?: throw IllegalStateException("无法打开所选 ZIP 文件")
        var needCover = cover.length() <= 0L
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (isImageEntry(entry)) {
                    count++
                    if (needCover) {
                        temp.outputStream().use { output -> copyLimited(zip, output, MAX_PAGE_BYTES) }
                        needCover = false
                    }
                }
                entry = zip.nextEntry
            }
        }
        if (temp.length() > 0L) {
            if (cover.exists()) cover.delete()
            if (!temp.renameTo(cover)) {
                temp.copyTo(cover, overwrite = true)
                temp.delete()
            }
        } else {
            temp.delete()
        }
        if (count > 0) countFile.writeText(count.toString())
        return count.takeIf { it > 0 }
    } catch (_: Exception) {
        temp.delete()
        return null
    }
}

/** 已经探测过页数时直接返回，避免详情页重复扫描 ZIP。 */
internal fun cachedPageCount(context: Context, comic: Comic): Int? {
    val countFile = File(File(cacheRoot(context), "covers"), "${comic.key}.count")
    return countFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()?.takeIf { it > 0 }
}

/**
 * 载入一本书的完整页表。
 * 依次尝试：原始文件中央目录 → 本地副本中央目录 → 已验证的页表清单 → 顺序扫描兜底。
 * 只有中央目录或页表清单成功时才认为页数可信，按需缓存里的若干页永远不会被当成整本。
 */
internal fun loadComicPages(context: Context, comic: Comic): ComicPages {
    val dir = pageDir(context, comic)

    val fromUri = runCatching { readZipPages(context, comic) }.getOrNull()
    if (!fromUri.isNullOrEmpty()) {
        dir.mkdirs()
        val pages = fromUri.mapIndexed { index, entry ->
            val displayName = entry.name.replace('\\', '/').substringAfterLast('/')
            ComicPage(displayName, pageFile(dir, index, displayName), entry, entry.name)
        }
        writePageManifest(dir, PageManifest(comic.key, pages.map { it.zipName }, true))
        return ComicPages(pages, ComicArchive.FromUri(comic.uri), true)
    }

    // 原文件无法随机读取（部分 SAF 来源）：建立本地副本，用副本的中央目录得到权威页表，只按需解压当前页。
    val copy = runCatching { ensureZipCopy(context, comic) }.getOrNull()
    val fromCopy = copy?.let { runCatching { readZipPagesFromFile(it) }.getOrNull() }
    if (!fromCopy.isNullOrEmpty()) {
        // 记录副本最近使用时间，供副本预算淘汰时判断冷热。
        copy?.let { runCatching { it.setLastModified(System.currentTimeMillis()) } }
        dir.mkdirs()
        val pages = fromCopy.mapIndexed { index, entry ->
            val displayName = entry.name.replace('\\', '/').substringAfterLast('/')
            ComicPage(displayName, pageFile(dir, index, displayName), entry, entry.name)
        }
        writePageManifest(dir, PageManifest(comic.key, pages.map { it.zipName }, true))
        return ComicPages(pages, ComicArchive.FromFile(copy), true)
    }

    // 来源暂时失效：按已保存的完整页表展示，缺页在阅读器里显示为可重试。
    readPageManifest(dir, comic.key)?.takeIf { it.complete && it.names.isNotEmpty() }?.let { manifest ->
        val pages = manifest.names.mapIndexed { index, zipName ->
            val displayName = zipName.replace('\\', '/').substringAfterLast('/')
            ComicPage(displayName, pageFile(dir, index, displayName), null, zipName)
        }
        return ComicPages(pages, null, true)
    }

    return extractAllPages(context, comic, dir)
}

/** 中央目录完全无法解析时的兜底：顺序扫描整本解压，成功后才写入完整页表清单。 */
private fun extractAllPages(context: Context, comic: Comic, dir: File): ComicPages {
    dir.parentFile?.mkdirs()
    val staging = File(dir.parentFile, "${dir.name}.new-${UUID.randomUUID()}")
    if (!staging.mkdirs()) throw IOException("无法创建页面缓存目录")

    val names = mutableListOf<String>()
    try {
        val input = context.contentResolver.openInputStream(comic.uri)
            ?: throw IOException("无法打开所选 ZIP 文件")
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (isImageEntry(entry)) {
                    val displayName = entry.name.replace('\\', '/').substringAfterLast('/')
                    val target = pageFile(staging, names.size, displayName)
                    target.parentFile?.mkdirs()
                    val temp = File(staging, "${target.name}.extract-${UUID.randomUUID()}.tmp")
                    try {
                        temp.outputStream().use { output -> copyLimited(zip, output, MAX_PAGE_BYTES) }
                        validateExtractedImage(temp)
                        publishTempFile(temp, target)
                        names += entry.name
                    } catch (e: Exception) {
                        temp.delete()
                        throw e
                    }
                }
                entry = zip.nextEntry
            }
        }

        if (names.isEmpty()) {
            throw IOException("ZIP 中没有找到支持的图片")
        }
        publishDirectory(staging, dir)
        val pages = names.mapIndexed { index, zipName ->
            val displayName = zipName.replace('\\', '/').substringAfterLast('/')
            ComicPage(displayName, pageFile(dir, index, displayName), null, zipName)
        }
        writePageManifest(dir, PageManifest(comic.key, names, true))
        return ComicPages(pages, null, true)
    } catch (e: Exception) {
        staging.deleteRecursively()
        throw e
    }
}

private const val PAGE_MANIFEST_NAME = "pages.json"

private fun writePageManifest(dir: File, manifest: PageManifest) {
    runCatching {
        dir.mkdirs()
        val json = JSONObject()
        json.put("source", manifest.sourceKey)
        json.put("complete", manifest.complete)
        json.put("names", JSONArray(manifest.names))
        val temp = File(dir, "$PAGE_MANIFEST_NAME.tmp")
        temp.writeText(json.toString())
        val target = File(dir, PAGE_MANIFEST_NAME)
        if (target.exists() && !target.delete()) throw IOException("无法替换页表清单")
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }
}

private fun readPageManifest(dir: File, sourceKey: String): PageManifest? = runCatching {
    val file = File(dir, PAGE_MANIFEST_NAME)
    if (!file.isFile) return null
    val json = JSONObject(file.readText())
    if (json.optString("source") != sourceKey) return null
    val array = json.optJSONArray("names") ?: return null
    val names = mutableListOf<String>()
    for (index in 0 until array.length()) {
        array.optString(index).takeIf { it.isNotBlank() }?.let { names += it }
    }
    PageManifest(sourceKey, names, json.optBoolean("complete", false))
}.getOrNull()

private fun publishDirectory(staging: File, target: File) {
    if (!target.exists()) {
        if (!staging.renameTo(target)) throw IOException("无法发布页面缓存目录")
        return
    }

    val backup = File(target.parentFile, "${target.name}.old-${UUID.randomUUID()}")
    if (!target.renameTo(backup)) throw IOException("无法切换旧页面缓存目录")
    if (!staging.renameTo(target)) {
        backup.renameTo(target)
        throw IOException("无法发布新页面缓存目录")
    }
    backup.deleteRecursively()
}

/** 删除不再属于当前书架的页面/封面缓存，以及所有已经没用的 ZIP 副本。 */
internal fun pruneCaches(context: Context, keepKeys: Set<String>) {
    // ZIP 副本现在会被按需读取复用，只能清理已不在书架上的书，不能整目录删除。
    File(cacheRoot(context), "zips").listFiles()?.forEach { entry ->
        val key = entry.name.substringBefore('.')
        if (key !in keepKeys) entry.deleteRecursively()
    }
    listOf("pages", "covers").forEach { sub ->
        val dir = File(cacheRoot(context), sub)
        dir.listFiles()?.forEach { entry ->
            val key = if (entry.isDirectory) entry.name else entry.name.substringBefore('.')
            if (key !in keepKeys) entry.deleteRecursively()
        }
    }
    // 清理 0.2 版本遗留在 cacheDir 根目录的整本 ZIP 副本和页面目录。
    context.cacheDir.listFiles()?.forEach { entry ->
        if (entry.name.startsWith("zip_") || entry.name.startsWith("pages_")) {
            entry.deleteRecursively()
        }
    }
}

private val pageTrimLock = ReentrantLock()

@Volatile
private var lastPageTrimAt = 0L

/**
 * 合并打开阅读器时的清理请求：统计整个 pages 目录会产生磁盘遍历，
 * 同一进程内至少间隔一段时间再执行；多个入口并发时只保留一个清理任务。
 */
internal fun maybeTrimPageCache(
    context: Context,
    keepKey: String?,
    keepFiles: Set<String> = emptySet(),
    force: Boolean = false,
    minIntervalMs: Long = 10L * 60L * 1000L,
    limitBytes: Long = 1_500L * 1024 * 1024
) {
    val now = System.currentTimeMillis()
    if (!force && now - lastPageTrimAt < minIntervalMs) return
    if (!pageTrimLock.tryLock()) return
    try {
        if (!force && System.currentTimeMillis() - lastPageTrimAt < minIntervalMs) return
        trimPageCache(context, keepKey, keepFiles, limitBytes)
        lastPageTrimAt = System.currentTimeMillis()
    } finally {
        pageTrimLock.unlock()
    }
}

/** 自上次清理以来累计写入的页字节数，达到阈值时按写入量触发一次合并清理。 */
private val pageBytesSinceTrim = AtomicLong(0L)
private const val PAGE_TRIM_WRITE_TRIGGER = 96L * 1024 * 1024

internal fun notePageCacheWritten(bytes: Long) {
    if (bytes > 0L) pageBytesSinceTrim.addAndGet(bytes)
}

/** 写入量超过阈值时返回 true 并清零，由调用方在后台线程执行清理。 */
internal fun consumePageWriteTrigger(): Boolean {
    if (pageBytesSinceTrim.get() < PAGE_TRIM_WRITE_TRIGGER) return false
    pageBytesSinceTrim.set(0L)
    return true
}

/** 页面缓存上限：超过后按最近使用时间淘汰，先清其他书，再清当前书里远离阅读位置的冷页。 */
internal fun trimPageCache(
    context: Context,
    keepKey: String?,
    keepFiles: Set<String> = emptySet(),
    limitBytes: Long = 1_500L * 1024 * 1024
) {
    val dir = File(cacheRoot(context), "pages")
    val folders = dir.listFiles()?.filter { it.isDirectory } ?: return
    val sizes = folders.associateWith { folderSize(it) }
    var total = sizes.values.sum()
    if (total <= limitBytes) return

    // 先淘汰不在阅读中的旧书（正在读的一本整目录保留）。
    val others = folders.filter { it.name != keepKey }.sortedBy { it.lastModified() }
    for (candidate in others) {
        if (total <= limitBytes) return
        val size = sizes[candidate] ?: continue
        if (candidate.deleteRecursively()) total -= size
    }
    if (total <= limitBytes) return

    // 仍在超预算：淘汰当前漫画里很久没看过的页，当前页、邻近页和正在写入的文件受保护。
    val keepDir = folders.firstOrNull { it.name == keepKey } ?: return
    val coldPages = keepDir
        .listFiles { file -> file.isFile && isImageName(file.name) && file.absolutePath !in keepFiles }
        ?.sortedBy { it.lastModified() }
        ?: return
    for (page in coldPages) {
        if (total <= limitBytes) return
        val length = page.length()
        if (page.delete()) total -= length
    }

    // 页面缓存压到预算内后，再检查本地 ZIP 副本（兼容来源按需读取要用到）。
    trimZipCache(context, keepKey, limitBytes = ZIP_COPY_BUDGET_BYTES)
}

/** 本地 ZIP 副本预算：超出后按最近使用时间删除旧副本，正在读的一本受保护。 */
private const val ZIP_COPY_BUDGET_BYTES = 2L * 1024 * 1024 * 1024

private fun trimZipCache(context: Context, keepKey: String?, limitBytes: Long) {
    val dir = File(cacheRoot(context), "zips")
    val files = dir.listFiles()?.filter { it.isFile } ?: return
    var total = files.sumOf { it.length() }
    if (total <= limitBytes) return
    val candidates = files
        .filter { it.name.substringBefore('.') != keepKey }
        .sortedBy { it.lastModified() }
    for (candidate in candidates) {
        if (total <= limitBytes) return
        val length = candidate.length()
        if (candidate.delete()) total -= length
    }
}

/** 页面被重新查看时节流更新访问时间，供后续 LRU 淘汰使用。 */
internal fun markPageAccessed(file: File) {
    runCatching {
        val now = System.currentTimeMillis()
        if (file.isFile && now - file.lastModified() > 60_000L) {
            file.setLastModified(now)
            file.parentFile?.setLastModified(now)
        }
    }
}

private fun folderSize(dir: File): Long =
    dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

internal fun readTags(prefs: SharedPreferences, uri: Uri): List<String> = runCatching {
    val array = JSONArray(prefs.getString("tags_${canonicalComicId(uri)}", "[]") ?: "[]")
    buildList {
        for (index in 0 until array.length()) {
            array.optString(index).takeIf { it.isNotBlank() }?.let(::add)
        }
    }
}.getOrDefault(emptyList()).distinct()

internal fun writeTags(prefs: SharedPreferences, uri: Uri, tags: List<String>) {
    prefs.edit().putString("tags_${canonicalComicId(uri)}", JSONArray(tags).toString()).apply()
}

private fun cacheRoot(context: Context): File = File(context.cacheDir, "library")

private val zipCopyLocks = Array(16) { ReentrantLock() }

private fun ensureZipCopy(context: Context, comic: Comic): File {
    val dir = File(cacheRoot(context), "zips")
    dir.mkdirs()
    val target = File(dir, "${comic.key}.zip")
    val stale = !target.isFile ||
        target.length() == 0L ||
        (comic.size > 0L && target.length() != comic.size)
    if (!stale) {
        runCatching { target.setLastModified(System.currentTimeMillis()) }
        return target
    }

    val lock = zipCopyLocks[(comic.key.hashCode() and Int.MAX_VALUE) % zipCopyLocks.size]
    lock.withLock {
        val stillStale = !target.isFile ||
            target.length() == 0L ||
            (comic.size > 0L && target.length() != comic.size)
        if (!stillStale) return target

        val temp = File.createTempFile("zipcopy-", ".tmp", dir)
        try {
            context.contentResolver.openInputStream(comic.uri)?.use { input ->
                temp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
            } ?: throw IllegalStateException("无法打开所选 ZIP 文件")
            if (comic.size > 0L && temp.length() != comic.size) {
                throw IOException("ZIP 复制不完整")
            }
            publishTempFile(temp, target)
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }
    return target
}

private fun isImageEntry(entry: ZipEntry): Boolean =
    !entry.isDirectory && isImageName(entry.name)

/** 判断 ZIP 条目是否是支持的图片（忽略目录、__MACOSX 和隐藏文件）。 */
private fun isImageName(rawName: String): Boolean {
    val normalized = rawName.replace('\\', '/')
    if (normalized.startsWith("__MACOSX/")) return false
    val baseName = normalized.substringAfterLast('/')
    if (baseName.startsWith(".")) return false
    return baseName.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
}

/** 让 “1、2、10” 按数字而不是字典序排序。 */
private fun naturalKey(input: String): String = NATURAL_CHUNKS.findAll(input.lowercase()).joinToString("\u0000") { match ->
    val part = match.value
    if (part.firstOrNull()?.isDigit() == true) {
        part.trimStart('0').ifEmpty { "0" }.padStart(20, '0')
    } else {
        part
    }
}

private fun safeFileName(name: String): String {
    val cleaned = INVALID_FILE_CHARS.replace(name, "_").trim().trim('.')
    val fallback = cleaned.ifEmpty { "page" }
    val extension = fallback.substringAfterLast('.', "").take(10)
    val base = fallback.substringBeforeLast('.').ifEmpty { "page" }.take(60)
    return if (extension.isEmpty()) base else "$base.$extension"
}

/** ZIP 中央目录中的一页：记录数据位置，阅读时按需解压，不必复制整本 ZIP。 */
internal data class ZipPage(
    val name: String,
    val offset: Long,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val crc: Long,
    val method: Int,
    val encrypted: Boolean
)

private fun pageDir(context: Context, comic: Comic): File =
    File(File(cacheRoot(context), "pages"), comic.key)

private fun pageFile(dir: File, index: Int, displayName: String): File =
    File(dir, index.toString().padStart(4, '0') + "_" + safeFileName(displayName))

/**
 * 只读 ZIP 尾部的中央目录，返回按自然顺序排好的图片页。
 * 几 GB / 几千页的 ZIP 也只需读几十 KB；解析失败时返回 null 交给流式兜底。
 */
internal fun readZipPages(context: Context, comic: Comic): List<ZipPage>? = runCatching {
    withArchiveChannel(context, ComicArchive.FromUri(comic.uri)) { channel -> parseZipChannel(channel) }
}.getOrNull()

internal fun readZipPagesFromFile(file: File): List<ZipPage>? = runCatching {
    RandomAccessFile(file, "r").use { raf -> parseZipChannel(raf.channel) }
}.getOrNull()

/** 打开可随机读取的通道：原始文件优先，其次使用受缓存预算管理的本地 ZIP 副本。 */
private inline fun <T> withArchiveChannel(
    context: Context,
    archive: ComicArchive,
    block: (FileChannel) -> T
): T = when (archive) {
    is ComicArchive.FromFile -> RandomAccessFile(archive.file, "r").use { raf -> block(raf.channel) }
    is ComicArchive.FromUri -> {
        val descriptor = context.contentResolver.openFileDescriptor(archive.uri, "r")
            ?: throw IllegalStateException("无法打开所选 ZIP 文件")
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input -> block(input.channel) }
    }
}

private fun parseZipChannel(channel: FileChannel): List<ZipPage>? {
    val size = channel.size()
    if (size < 22L) return null

    val tailLength = minOf(size, 66_000L).toInt()
    val tail = ByteBuffer.allocate(tailLength).order(ByteOrder.LITTLE_ENDIAN)
    readFully(channel, size - tailLength, tail)

    var eocd = -1
    for (index in tailLength - 22 downTo 0) {
        if (tail.getInt(index) == 0x06054b50) {
            val commentLength = tail.getShort(index + 20).unsigned()
            if (index + 22 + commentLength <= tailLength) {
                eocd = index
                break
            }
        }
    }
    if (eocd < 0) return null

    var totalEntries = tail.getShort(eocd + 10).unsigned().toLong()
    var directorySize = tail.getInt(eocd + 12).unsigned()
    var directoryOffset = tail.getInt(eocd + 16).unsigned()

    if (totalEntries == 0xFFFFL || directorySize == 0xFFFFFFFFL || directoryOffset == 0xFFFFFFFFL) {
        val zip64 = readZip64End(channel, tail, eocd) ?: return null
        totalEntries = zip64.first
        directorySize = zip64.second
        directoryOffset = zip64.third
    }

    if (totalEntries <= 0L || directorySize <= 0L || directorySize > MAX_CENTRAL_DIR_BYTES) return null
    if (directoryOffset < 0L || directoryOffset + directorySize > size) return null

    val directory = ByteBuffer.allocate(directorySize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
    readFully(channel, directoryOffset, directory)
    return parseCentralDirectory(directory)
}

/** ZIP64：中央目录的位置和大小在 EOCD 记录之前，需要多读两条记录。 */
private fun readZip64End(channel: FileChannel, tail: ByteBuffer, eocd: Int): Triple<Long, Long, Long>? {
    val locator = eocd - 20
    if (locator < 0 || tail.getInt(locator) != 0x07064b50) return null
    val recordOffset = tail.getLong(locator + 8)
    val record = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
    readFully(channel, recordOffset, record)
    if (record.getInt(0) != 0x06064b50) return null
    return Triple(record.getLong(32), record.getLong(40), record.getLong(48))
}

private fun parseCentralDirectory(buffer: ByteBuffer): List<ZipPage> {
    val pages = mutableListOf<ZipPage>()
    var position = 0
    while (position + 46 <= buffer.limit()) {
        if (buffer.getInt(position) != 0x02014b50) break

        val flags = buffer.getShort(position + 8).unsigned()
        val method = buffer.getShort(position + 10).unsigned()
        val crc = buffer.getInt(position + 16).unsigned()
        var compressed = buffer.getInt(position + 20).unsigned()
        var uncompressed = buffer.getInt(position + 24).unsigned()
        val nameLength = buffer.getShort(position + 28).unsigned()
        val extraLength = buffer.getShort(position + 30).unsigned()
        val commentLength = buffer.getShort(position + 32).unsigned()
        var localOffset = buffer.getInt(position + 42).unsigned()

        val nameStart = position + 46
        val extraStart = nameStart + nameLength
        val extraEnd = extraStart + extraLength

        // ZIP64 扩展字段：某些条目的大小或偏移写在 extra 里。
        if (uncompressed == 0xFFFFFFFFL || compressed == 0xFFFFFFFFL || localOffset == 0xFFFFFFFFL) {
            var extraPos = extraStart
            while (extraPos + 4 <= extraEnd) {
                val id = buffer.getShort(extraPos).unsigned()
                val dataSize = buffer.getShort(extraPos + 2).unsigned()
                if (id == 0x0001) {
                    var dataPos = extraPos + 4
                    if (uncompressed == 0xFFFFFFFFL && dataPos + 8 <= extraEnd) {
                        uncompressed = buffer.getLong(dataPos)
                        dataPos += 8
                    }
                    if (compressed == 0xFFFFFFFFL && dataPos + 8 <= extraEnd) {
                        compressed = buffer.getLong(dataPos)
                        dataPos += 8
                    }
                    if (localOffset == 0xFFFFFFFFL && dataPos + 8 <= extraEnd) {
                        localOffset = buffer.getLong(dataPos)
                    }
                }
                extraPos += 4 + dataSize
            }
        }

        val nameBytes = ByteArray(nameLength)
        for (index in 0 until nameLength) nameBytes[index] = buffer.get(nameStart + index)
        val name = decodeZipName(nameBytes, flags)

        if (isImageName(name)) {
            pages += ZipPage(
                name = name,
                offset = localOffset,
                compressedSize = compressed,
                uncompressedSize = uncompressed,
                crc = crc,
                method = method,
                encrypted = (flags and 0x1) != 0
            )
        }

        position += 46 + nameLength + extraLength + commentLength
        if (pages.size >= 20_000) break
    }
    return pages
}

/** 没设置 UTF-8 标志位的 ZIP 多来自中文 Windows，用 GBK 解码。 */
private fun decodeZipName(bytes: ByteArray, flags: Int): String {
    if (flags and 0x800 != 0) return String(bytes, Charsets.UTF_8)
    val gbk = runCatching { charset("GBK") }.getOrNull() ?: return String(bytes, Charsets.UTF_8)
    return String(bytes, gbk)
}

private val pageExtractLocks = Array(64) { ReentrantLock() }

/**
 * 按需解压 ZIP 中的一页到 target；已存在且未要求强制重取时直接跳过。
 * [force] 用于重试：先丢弃可能已损坏的旧缓存，再从来源重新解压。
 * 同一目标页通过分段锁合并并发请求，不同页面仍可有限并行提取。
 */
internal fun extractZipPage(
    context: Context,
    archive: ComicArchive,
    page: ZipPage,
    target: File,
    force: Boolean = false
) {
    if (!force && target.isFile && target.length() > 0L) {
        markPageAccessed(target)
        return
    }

    val lockIndex = (target.absolutePath.hashCode() and Int.MAX_VALUE) % pageExtractLocks.size
    pageExtractLocks[lockIndex].withLock {
        // 拿到锁后再次检查，避免正文、预加载和缩略图重复解压同一页。
        if (!force && target.isFile && target.length() > 0L) return@withLock
        if (page.encrypted) throw IOException("ZIP 已加密，无法读取页面")
        if (page.uncompressedSize > MAX_PAGE_BYTES || page.compressedSize > MAX_PAGE_BYTES) {
            throw IOException("单页文件过大，已停止解压")
        }
        if (force && target.isFile && !target.delete()) {
            throw IOException("无法清理旧的页面缓存")
        }

        target.parentFile?.mkdirs()
        withArchiveChannel(context, archive) { channel ->
            val header = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            readFully(channel, page.offset, header)
            if (header.getInt(0) != 0x04034b50) throw IOException("ZIP 结构异常，无法定位页面")
            val nameLength = header.getShort(26).unsigned()
            val extraLength = header.getShort(28).unsigned()
            val dataStart = page.offset + 30 + nameLength + extraLength

            val bounded = BoundedChannelInputStream(channel, dataStart, page.compressedSize)
            val source: InputStream = when (page.method) {
                0 -> bounded
                // ZIP 的 deflate 数据是裸流，没有 zlib 头，必须用 nowrap 模式解压。
                8 -> InflaterInputStream(bounded, Inflater(true))
                else -> throw IOException("不支持的压缩方式：${page.method}")
            }

            val temp = File.createTempFile("page-", ".extract.tmp", target.parentFile)
            try {
                val crc = CRC32()
                source.use { stream ->
                    temp.outputStream().use { rawOutput ->
                        val output = CheckedOutputStream(rawOutput, crc)
                        copyLimited(stream, output, MAX_PAGE_BYTES)
                        output.flush()
                    }
                }
                if (page.crc != 0L && crc.value != page.crc) {
                    throw IOException("页面校验失败，ZIP 数据可能已损坏")
                }
                validateExtractedImage(temp)
                publishTempFile(temp, target)
                notePageCacheWritten(target.length())
                markPageAccessed(target)
            } catch (e: Exception) {
                // 只清理本次独立临时文件；不能删除其他任务可能已经发布的最终文件。
                temp.delete()
                throw e
            }
        }
    }
}

/** 校验已有页面缓存是否可用；被截断或解码失败的缓存会被删除，让重试能够重新解压。 */
internal fun validateCachedPage(file: File): Boolean {
    if (!(file.isFile && file.length() > 0L)) return false
    return runCatching {
        validateExtractedImage(file)
        true
    }.getOrElse {
        file.delete()
        false
    }
}

private fun validateExtractedImage(file: File) {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) {
        throw IOException("图片格式不受支持或文件已损坏")
    }
}

/** 同目录临时文件写完后原子发布；任何读者都不会看到直接写入最终路径的半文件。 */
private fun publishTempFile(temp: File, target: File) {
    target.parentFile?.mkdirs()
    if (target.exists() && !target.delete()) {
        throw IOException("无法替换旧缓存文件")
    }
    if (temp.renameTo(target)) return

    val publishTemp = File(
        target.parentFile,
        ".${target.name}.publish-${UUID.randomUUID()}.tmp"
    )
    try {
        temp.copyTo(publishTemp, overwrite = true)
        if (target.exists() && !target.delete()) {
            throw IOException("无法替换旧缓存文件")
        }
        if (!publishTemp.renameTo(target)) {
            throw IOException("无法发布缓存文件")
        }
    } finally {
        publishTemp.delete()
        temp.delete()
    }
}

private fun readFully(channel: FileChannel, position: Long, buffer: ByteBuffer) {
    buffer.clear()
    var cursor = position
    while (buffer.hasRemaining()) {
        val read = channel.read(buffer, cursor)
        if (read < 0) throw EOFException("ZIP 文件不完整")
        cursor += read
    }
    buffer.flip()
}

/** 只读取 ZIP 中指定的一段数据，避免把整本漫画读进内存。 */
private class BoundedChannelInputStream(
    private val channel: FileChannel,
    start: Long,
    private var remaining: Long
) : InputStream() {
    init {
        channel.position(start)
    }

    override fun read(): Int {
        if (remaining <= 0L) return -1
        val single = ByteBuffer.allocate(1)
        if (channel.read(single) <= 0) return -1
        remaining--
        return single.get(0).toInt() and 0xFF
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0L) return -1
        val wanted = minOf(length.toLong(), remaining).toInt()
        val buffer = ByteBuffer.wrap(bytes, offset, wanted)
        val read = channel.read(buffer)
        if (read > 0) remaining -= read
        return read
    }

    override fun available(): Int = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun copyLimited(input: InputStream, output: OutputStream, limit: Long) {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > limit) throw IOException("解压内容过大，已停止")
        output.write(buffer, 0, read)
    }
}

private fun Short.unsigned(): Int = toInt() and 0xFFFF

private fun Int.unsigned(): Long = toLong() and 0xFFFFFFFFL
