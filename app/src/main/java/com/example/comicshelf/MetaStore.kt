package com.example.comicshelf

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject

/** 单个文件的元数据：标签 + 作者。 */
data class FileMeta(val tags: List<String> = emptyList(), val author: String = "")

/**
 * 同名边车文件：与文件放在同一个文件夹里，例如
 * `01_猎魔人手册.zip` 对应 `01_猎魔人手册.zip.json`。
 * 内容为 {"tags":[...],"author":"..."}，不动原文件本体。
 */
internal object MetaStore {
    fun sidecarName(fileName: String): String = "$fileName.json"

    private fun parentUri(fileUri: Uri): Uri? {
        val docId = runCatching { DocumentsContract.getDocumentId(fileUri) }.getOrNull() ?: return null
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(fileUri) }.getOrNull() ?: return null
        val authority = fileUri.authority ?: return null
        val parentId = docId.substringBeforeLast('/', "").ifEmpty { treeDocId }
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, treeDocId)
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
    }

    private fun findChild(context: Context, parent: Uri, name: String): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            parent,
            DocumentsContract.getDocumentId(parent)
        )
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            ),
            null,
            null,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val display = cursor.getString(1) ?: continue
                if (display == name) {
                    val id = cursor.getString(0) ?: continue
                    return DocumentsContract.buildDocumentUriUsingTree(parent, id)
                }
            }
        }
        return null
    }

    fun read(context: Context, fileUri: Uri, fileName: String): FileMeta? {
        val parent = parentUri(fileUri) ?: return null
        val child = findChild(context, parent, sidecarName(fileName)) ?: return null
        return runCatching {
            context.contentResolver.openInputStream(child)?.use { input ->
                val json = JSONObject(input.readBytes().toString(Charsets.UTF_8))
                val tags = json.optJSONArray("tags")?.let { array ->
                    buildList {
                        for (i in 0 until array.length()) {
                            array.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                } ?: emptyList()
                FileMeta(tags = tags, author = json.optString("author", ""))
            }
        }.getOrNull()
    }

    /** 写入边车文件；没有写权限或失败时返回 false。 */
    fun write(context: Context, fileUri: Uri, fileName: String, meta: FileMeta): Boolean {
        val parent = parentUri(fileUri) ?: return false
        val name = sidecarName(fileName)
        return runCatching {
            val target = findChild(context, parent, name)
                ?: DocumentsContract.createDocument(
                    context.contentResolver,
                    parent,
                    "application/json",
                    name
                )
                ?: return false
            val text = JSONObject().apply {
                put("tags", JSONArray(meta.tags))
                put("author", meta.author)
            }.toString()
            context.contentResolver.openOutputStream(target, "wt")?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
            } ?: return false
            true
        }.getOrDefault(false)
    }
}
