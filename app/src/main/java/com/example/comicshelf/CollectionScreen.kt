package com.example.comicshelf

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
    onOpenComic: (Comic) -> Unit
) {
    val context = LocalContext.current

    BackHandler { onBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "${group.name}（${group.comics.size}）",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("返回") }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            // 与书架一致：竖屏 4 列、横屏 6 列，向下滑动
            val portrait = maxWidth < maxHeight
            val columns = if (portrait) 4 else 6
            val gap = 16.dp
            val cellWidth = (maxWidth - gap * (columns - 1)) / columns
            val maxCover = DpSize(cellWidth, cellWidth / 0.72f)
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(gap),
                horizontalArrangement = Arrangement.spacedBy(gap),
                contentPadding = PaddingValues(bottom = 28.dp)
            ) {
                items(group.comics, key = { it.uri.toString() }) { comic ->
                    ComicCard(
                        comic = comic,
                        cover = coverFile(context, comic),
                        maxCover = maxCover,
                        onOpen = { onOpenComic(comic) }
                    )
                }
            }
        }
    }
}
