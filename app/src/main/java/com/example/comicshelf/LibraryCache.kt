package com.example.comicshelf

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 书架缓存：把上次扫描到的漫画/视频/小说/音乐列表存到 filesDir，
 * 下次打开应用先用缓存立即显示，再在后台静默重新扫描。
 */
internal object LibraryCache {
    private fun file(context: Context, key: String) = File(context.filesDir, "shelf_$key.json")

    private fun folderFile(context: Context, key: String) =
        File(context.filesDir, "shelf_${key}_folder.txt")

    /** 记住这份缓存对应哪个文件夹，切回该分区时才能放心直接用缓存。 */
    fun saveFolder(context: Context, key: String, folder: Uri?) {
        runCatching {
            val target = folderFile(context, key)
            if (folder == null) target.delete() else target.writeText(folder.toString())
        }
    }

    fun folderOf(context: Context, key: String): String? = runCatching {
        folderFile(context, key).takeIf { it.isFile }?.readText()?.trim()
    }.getOrNull()

    fun saveComics(context: Context, comics: List<Comic>) {
        val array = JSONArray()
        comics.forEach { comic ->
            array.put(
                JSONObject().apply {
                    put("uri", comic.uri.toString())
                    put("name", comic.name)
                    put("size", comic.size)
                    put("lastModified", comic.lastModified)
                    put("fileName", comic.fileName)
                }
            )
        }
        runCatching { file(context, "comics").writeText(array.toString()) }
    }

    fun loadComics(context: Context): List<Comic> = runCatching {
        val source = file(context, "comics").takeIf { it.isFile } ?: return emptyList()
        val array = JSONArray(source.readText())
        buildList {
            for (i in 0 until array.length()) {
                val json = array.optJSONObject(i) ?: continue
                val uri = runCatching { Uri.parse(json.getString("uri")) }.getOrNull() ?: continue
                add(
                    Comic(
                        uri = uri,
                        name = json.optString("name"),
                        size = json.optLong("size"),
                        lastModified = json.optLong("lastModified"),
                        fileName = json.optString("fileName", json.optString("name") + ".zip")
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    fun saveMedia(context: Context, key: String, items: List<MediaItem>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("uri", item.uri.toString())
                    put("name", item.name)
                    put("fileName", item.fileName)
                    put("size", item.size)
                    put("lastModified", item.lastModified)
                }
            )
        }
        runCatching { file(context, key).writeText(array.toString()) }
    }

    fun loadMedia(context: Context, key: String): List<MediaItem> = runCatching {
        val source = file(context, key).takeIf { it.isFile } ?: return emptyList()
        val array = JSONArray(source.readText())
        buildList {
            for (i in 0 until array.length()) {
                val json = array.optJSONObject(i) ?: continue
                val uri = runCatching { Uri.parse(json.getString("uri")) }.getOrNull() ?: continue
                add(
                    MediaItem(
                        uri = uri,
                        name = json.optString("name"),
                        fileName = json.optString("fileName"),
                        size = json.optLong("size"),
                        lastModified = json.optLong("lastModified")
                    )
                )
            }
        }
    }.getOrDefault(emptyList())
}
