package com.example.mediahub

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

/**
 * 合集页：列出名称相同/相似的各部，点某一部进入它的详情页。
 * 样式与漫画书架一致（封面 + 名称 + 页数角标，一页 2 行、每行 6 部）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComicCollectionScreen(
    group: ComicGroup,
    tagsFor: (Comic) -> List<String>,
    onBack: () -> Unit,
    onOpenComic: (Comic) -> Unit,
    onMenu: () -> Unit = {}
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val bottomInsetDp = with(density) {
        androidx.compose.foundation.layout.WindowInsets.navigationBars.getBottom(density).toDp()
    }

    BackHandler { onBack() }

    DisposableEffect(Unit) {
        val activityWindow = (context as? android.app.Activity)?.window
        val controller = activityWindow?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, it.decorView)
        }
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        activityWindow?.navigationBarColor = android.graphics.Color.rgb(0x2F, 0x6B, 0xD8)
        activityWindow?.navigationBarDividerColor = android.graphics.Color.rgb(0x2F, 0x6B, 0xD8)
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

    Scaffold(
        containerColor = ShelfBarBlue,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = ShelfBarBlue,
                    titleContentColor = androidx.compose.ui.graphics.Color.White,
                    navigationIconContentColor = androidx.compose.ui.graphics.Color.White
                ),
                title = {
                    Text(
                        "${group.name}（${group.comics.size}）",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onMenu) {
                            Icon(Icons.Default.Menu, contentDescription = "主菜单")
                        }
                        TextButton(
                            onClick = onBack,
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = androidx.compose.ui.graphics.Color.White
                            )
                        ) { Text("返回") }
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding(), bottom = bottomInsetDp)
                .background(ShelfWood)
        ) {
            // 与书架一致：每行 5 个；横屏按高度反推封面，一屏约两行。
            val portrait = maxWidth < maxHeight
            val columns = 5
            val fillerCount = (columns - group.comics.size % columns) % columns
            val maxCover = if (portrait) {
                val cover = maxWidth / columns - 16.dp
                DpSize(cover, cover / 0.72f)
            } else {
                val plankH = 52.dp
                val topGap = 12.dp
                val rowBudget = maxHeight / 2
                var coverH = rowBudget - plankH - topGap
                var coverW = coverH * 0.72f
                val maxW = maxWidth / columns - 18.dp
                if (coverW > maxW) {
                    coverW = maxW
                    coverH = coverW / 0.72f
                }
                DpSize(coverW, coverH)
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(0.dp),
                horizontalArrangement = Arrangement.spacedBy(0.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                items(group.comics, key = { it.uri.toString() }) { comic ->
                    ComicCard(
                        comic = comic,
                        cover = coverFile(context, comic),
                        maxCover = maxCover,
                        onOpen = { onOpenComic(comic) }
                    )
                }
                items(fillerCount) { EmptyShelfCell(maxCover) }
            }
        }
    }
}
