package com.example.mediahub

import androidx.activity.compose.BackHandler
import android.widget.Toast
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.drawBehind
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
    views: Int = 0,
    onBack: () -> Unit,
    onRead: () -> Unit,
    onAddTag: (String) -> Unit,
    onRemoveTag: (String) -> Unit,
    onEditAuthor: (String) -> Unit = {},
    onOpenAuthor: (String) -> Unit = {},
    onOpenTag: (String) -> Unit = {},
    onMenu: () -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    // 复制后给个反馈：系统选择菜单的"复制"没有回调，改为监听剪贴板变化。
    DisposableEffect(Unit) {
        val manager = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        val listener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
        }
        manager.addPrimaryClipChangedListener(listener)
        onDispose { manager.removePrimaryClipChangedListener(listener) }
    }
    val cover = remember(comic.key) { coverFile(context, comic) }
    var coverReady by remember(comic.key) { mutableStateOf(cover.isFile) }
    var pageCount by remember(comic.key) { mutableStateOf(cachedPageCount(context, comic)) }
    var tagEditorOpen by remember { mutableStateOf(false) }
    var authorEditorOpen by remember { mutableStateOf(false) }
    var retryToken by remember(comic.key) { mutableStateOf(0) }
    var probeFailed by remember(comic.key) { mutableStateOf(false) }

    BackHandler { onBack() }

    DisposableEffect(Unit) {
        val activityWindow = (context as? android.app.Activity)?.window
        val controller = activityWindow?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, it.decorView)
        }
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        activityWindow?.navigationBarColor = android.graphics.Color.rgb(0x2F, 0x6B, 0xD8)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            activityWindow?.isNavigationBarContrastEnforced = false
        }
        onDispose {
            activityWindow?.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                activityWindow?.isNavigationBarContrastEnforced = true
            }
            controller?.isAppearanceLightStatusBars = true
            controller?.isAppearanceLightNavigationBars = true
        }
    }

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
        containerColor = ShelfWood,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = ShelfBarBlue,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White
                ),
                title = { Text("漫画详情", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onMenu) {
                            Icon(Icons.Default.Menu, contentDescription = "主菜单")
                        }
                        TextButton(
                            onClick = onBack,
                            colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                        ) { Text("返回") }
                    }
                }
            )
        }
    ) { padding ->
        val detailWood = painterResource(R.drawable.shelf_wood)
        // 点空白处取消文字选中：改这个 key 会重建 SelectionContainer，选中状态随之清掉。
        var clearSelectionKey by remember { mutableIntStateOf(0) }
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .drawBehind { with(detailWood) { draw(size) } }
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var consumed = false
                        var moved = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: break
                            if (change.isConsumed) consumed = true
                            if ((change.position - down.position).getDistance() > 24f) moved = true
                            if (!change.pressed) {
                                // 没点到按钮、也没在拖动 → 当作"点空白"，取消选中
                                if (!consumed && !moved) clearSelectionKey++
                                break
                            }
                        }
                    }
                }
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
                        // 长按可选中其中一部分复制（不再放"复制"整名按钮）；点别处取消选中。
                        key(clearSelectionKey) {
                            SelectionContainer(Modifier.fillMaxWidth()) {
                                Text(
                                    comic.name,
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (author.isBlank()) "作者：未填写" else "作者：$author",
                            modifier = if (author.isNotBlank()) {
                                Modifier.clickable { onOpenAuthor(author) }
                            } else {
                                Modifier
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = if (author.isNotBlank()) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        TextButton(onClick = { authorEditorOpen = true }) { Text("编辑") }
                    }
                    if (probeFailed && pageCount == null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "无法读取漫画，请检查 ZIP 文件",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                            TextButton(onClick = { retryToken++ }) { Text("重试") }
                        }
                    } else {
                        Text(
                            if (pageCount != null) "共 ${pageCount}P" else "读取中…",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    // 页数下面一行：眼睛图标 + 浏览数
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        EyeIcon(
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            "$views",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Spacer(Modifier.height(4.dp))
                    Text(
                        "标签",
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (tags.isEmpty()) {
                        Text(
                            "未添加标签",
                            style = MaterialTheme.typography.titleMedium,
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


/** 眼睛图标（画出来的，不依赖扩展图标库），后面跟浏览数。 */
@Composable
internal fun EyeIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = Path()
        path.moveTo(w * 0.04f, h / 2f)
        path.quadraticTo(w / 2f, -h * 0.10f, w * 0.96f, h / 2f)
        path.quadraticTo(w / 2f, h * 1.10f, w * 0.04f, h / 2f)
        drawPath(path, color = color, style = Stroke(width = h * 0.11f))
        drawCircle(color = color, radius = h * 0.15f, center = Offset(w / 2f, h / 2f))
    }
}