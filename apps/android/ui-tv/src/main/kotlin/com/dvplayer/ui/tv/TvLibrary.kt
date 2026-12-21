package com.dvplayer.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.CatalogHome
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.data.DvRepository
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme

/**
 * 媒体库列表页：网盘自建媒体库的卡片网格（库名 / 封面 / 条目数），首页入口卡进入。
 *
 * 数据与 [TvCloudHost] 同一条管线（[com.dvplayer.data.CloudCatalogRepository.home]），
 * 不另建索引；OK 进库浏览复用网盘工作台的库页（[TvCloudLibrary]，含筛选 / 打开详情），
 * 不重复造浏览组件。路由栈：列表 ↔ 库浏览，BACK 逐层回退，列表层 BACK 关本页回首页
 * （宿主的 [TvCloudHost] 同款口径）。空态 / 加载 / 失败都对齐网盘工作台的引导文案，
 * 不留空白屏。
 */
@Composable
fun TvLibraryScreen(
    repo: DvRepository,
    onOpenDetail: (String) -> Unit,
    /** 列表层 BACK：关本页回首页（宿主负责真正的页面切换）。 */
    onClose: () -> Unit,
) {
    val stack = remember { mutableStateListOf<Route>(Route.List) }
    val current = stack.lastOrNull() ?: Route.List
    BackHandler(enabled = true) {
        if (stack.size > 1) stack.removeAt(stack.lastIndex) else onClose()
    }
    Box(Modifier.fillMaxSize()) {
        when (val route = current) {
            is Route.List -> TvLibraryList(
                repo = repo,
                onOpenLibrary = { lib -> stack.add(Route.Library(lib.id, lib.name)) },
                onBack = onClose,
            )
            is Route.Library -> TvCloudLibrary(
                repo = repo,
                libraryId = route.id,
                initialTitle = route.title,
                onOpenDetail = onOpenDetail,
                onBack = { stack.removeAt(stack.lastIndex) },
            )
        }
    }
}

/** 本页路由栈：媒体库列表 ↔ 单个库浏览（复用 [TvCloudLibrary]）。 */
private sealed interface Route {
    data object List : Route
    data class Library(val id: Long, val title: String) : Route
}

/**
 * 媒体库列表：标题行 + 库卡片网格。封面取库海报首图（[CatalogLibrary.posters] /
 * [CatalogArtwork.poster]），没有图 TvImage 露卡片底色不塌布局。初始焦点落第一张卡。
 */
@Composable
private fun TvLibraryList(
    repo: DvRepository,
    onOpenLibrary: (CatalogLibrary) -> Unit,
    onBack: () -> Unit,
) {
    val palette = DvTheme.palette
    var home by remember { mutableStateOf<CatalogHome?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }

    LaunchedEffect(repo.catalogRevision, refreshTick) {
        loading = true
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess {
                home = it
                error = null
            }
            .onFailure { error = it.message }
        loading = false
    }

    val libraries = home?.libraries.orEmpty()
    // 初始焦点落第一张卡（ATV 惯例：进页焦点给第一个可操作项）。
    val firstCardFocus = remember { FocusRequester() }
    LaunchedEffect(libraries.isNotEmpty()) {
        if (libraries.isNotEmpty()) runCatching { firstCardFocus.requestFocus() }
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = TvSafeEdge, vertical = 20.dp),
    ) {
        // 标题行：返回按钮 + 标题 + 计数（返回钮与 BACK 同语义，关页回首页）。
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvDialogButton("返回", onClick = onBack)
            Spacer(Modifier.width(14.dp))
            Text(
                "媒体库",
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (libraries.isNotEmpty()) {
                Spacer(Modifier.width(10.dp))
                Text(
                    "${libraries.size} 个库",
                    color = palette.faint,
                    fontSize = 13.sp,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        when {
            loading && home == null -> Text(
                "正在读取媒体库…",
                color = palette.faint,
                fontSize = 14.sp,
            )
            error != null -> Column {
                Text("读取失败：$error", color = palette.danger, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                TvDialogButton("重试", onClick = { refreshTick++ })
            }
            libraries.isEmpty() -> Column {
                // 空态对齐网盘工作台的引导口径（不留空白屏）。
                Text("还没有媒体库。", color = palette.text, fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))
                Text(
                    "可在设置页的网盘工作台浏览网盘文件，并新建媒体库。",
                    color = palette.faint,
                    fontSize = 13.sp,
                )
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 148.dp),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(libraries, key = { it.id }) { lib ->
                    TvLibraryCard(
                        lib = lib,
                        onClick = { onOpenLibrary(lib) },
                        focusRequester = if (lib.id == libraries.first().id) firstCardFocus else null,
                    )
                }
            }
        }
    }
}

/**
 * 媒体库卡片：整卡可聚焦可点击（2:3 封面 + 库名 + 条目数 / 模式）。
 * 焦点环画在封面图上（2dp 主色）+ 聚焦放大走 tvFocusScale 惯例；标题并入
 * 可点击节点的合并语义（DPAD OK 与指针点击同一落点）。
 */
@Composable
private fun TvLibraryCard(
    lib: CatalogLibrary,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    val cover = lib.posters.firstOrNull()
        ?: lib.artworks.firstOrNull { !it.poster.isNullOrBlank() }?.poster
    Column(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusScale(focused),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .tvFocusRing(focused, shape),
        ) {
            TvImage(
                path = cover,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 224,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            lib.name,
            color = if (focused) palette.text else palette.subtle,
            fontSize = 13.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "${lib.count} 个视频 · ${libraryModeLabel(lib.mode)}",
            color = palette.faint,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}