package com.example.comicshelf

import androidx.activity.compose.BackHandler
import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 漫画详情页：左侧封面，右侧名称、页数、标签，标签下方是「管理标签」。
 * 底部按钮进入阅读器；从阅读器返回时仍回到本页。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ComicDetailScreen(
    comic: Comic,
    tags: List<String>,
    author: String = "",
    onBack: () -> Unit,
    onRead: () -> Unit,
    onAddTag: (String) -> Unit,
    onRemoveTag: (String) -> Unit,
    onEditAuthor: (String) -> Unit = {},
    onOpenTag: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val cover = remember(comic.key) { coverFile(context, comic) }
    var coverReady by remember(comic.key) { mutableStateOf(cover.isFile) }
    var pageCount by remember(comic.key) { mutableStateOf(cachedPageCount(context, comic)) }
    var tagEditorOpen by remember { mutableStateOf(false) }
    var authorEditorOpen by remember { mutableStateOf(false) }
    var retryToken by remember(comic.key) { mutableStateOf(0) }
    var probeFailed by remember(comic.key) { mutableStateOf(false) }

    BackHandler { onBack() }

    // 页数和封面都来自 ZIP 中央目录，通常瞬间完成；失败时给出明确提示而不是一直“读取中”。
    LaunchedEffect(comic.key, retryToken) {
        if (!coverReady || pageCount == null) {
            probeFailed = false
            val probed = withContext(Dispatchers.IO) {
                runCatching { probeComic(context, comic) }.getOrNull()
            }
            if (probed != null && probed > 0) pageCount = probed
            else if (pageCount == null) probeFailed = true
            coverReady = cover.isFile
        }
    }

    if (tagEditorOpen) {
        TagEditorDialog(
            comicName = comic.name,
            tags = tags,
            onAdd = onAddTag,
            onRemove = onRemoveTag,
            onDismiss = { tagEditorOpen = false }
        )
    }

    if (authorEditorOpen) {
        var authorInput by remember { mutableStateOf(author) }
        AlertDialog(
            onDismissRequest = { authorEditorOpen = false },
            title = { Text("作者") },
            text = {
                OutlinedTextField(
                    value = authorInput,
                    onValueChange = { authorInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("作者名称") }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onEditAuthor(authorInput.trim())
                    authorEditorOpen = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { authorEditorOpen = false }) { Text("取消") }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("漫画详情", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("返回") }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
        ) {
            val wide = maxWidth >= 600.dp

            val coverBlock: @Composable () -> Unit = {
                Box(
                    Modifier
                        .width(if (wide) 420.dp else 260.dp)
                        .aspectRatio(0.72f)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "ZIP",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (coverReady && cover.isFile) {
                        AsyncImage(
                            model = cover,
                            contentDescription = comic.name,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                    }
                }
            }

            val infoBlock: @Composable () -> Unit = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.Top) {
                        // 可长按选中其中一部分复制；右侧按钮一键复制整个文件名。
                        SelectionContainer(Modifier.weight(1f)) {
                            Text(
                                comic.name,
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(comic.name))
                            Toast.makeText(context, "已复制文件名", Toast.LENGTH_SHORT).show()
                        }) { Text("复制") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (author.isBlank()) "作者：未填写" else "作者：$author",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = { authorEditorOpen = true }) { Text("编辑") }
                    }
                    if (probeFailed && pageCount == null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "无法读取漫画，请检查 ZIP 文件",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.error
                            )
                            TextButton(onClick = { retryToken++ }) { Text("重试") }
                        }
                    } else {
                        Text(
                            if (pageCount != null) "${pageCount}P" else "读取中…",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Spacer(Modifier.height(4.dp))
                    Text(
                        "标签",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    if (tags.isEmpty()) {
                        Text(
                            "未添加标签",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            tags.forEach { tag ->
                                // 点标签 = 回书架并按这个标签筛选。
                                Surface(
                                    shape = RectangleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    onClick = { onOpenTag(tag) }
                                ) {
                                    Text(
                                        tag,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                            }
                        }
                    }
                    OutlinedButton(onClick = { tagEditorOpen = true }, shape = RectangleShape) { Text("管理标签") }

                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onRead,
                        shape = RectangleShape,
                        modifier = Modifier.height(52.dp)
                    ) {
                        Text("开始阅读", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }

            if (wide) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    coverBlock()
                    Box(Modifier.weight(1f)) { infoBlock() }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    coverBlock()
                    Box(Modifier.fillMaxWidth()) { infoBlock() }
                }
            }
        }
    }
}

/** 管理标签对话框：上方逐条删除，下方输入框添加。 */
@Composable
internal fun TagEditorDialog(
    comicName: String,
    tags: List<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var input by remember { mutableStateOf("") }

    fun submit() {
        val newTag = input.trim()
        if (newTag.isNotEmpty()) {
            onAdd(newTag)
            input = ""
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("管理标签")
                Text(
                    comicName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (tags.isEmpty()) {
                    Text("还没有标签", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                tags.forEach { tag ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(tag, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onRemove(tag) }) { Text("删除") }
                    }
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("输入标签名称") },
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        imeAction = androidx.compose.ui.text.input.ImeAction.Done
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { submit() })
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { submit() }) { Text("添加标签") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

