package com.dvplayer.ui.tv

import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.data.HomeFeed
import com.dvplayer.design.DvTheme
import com.dvplayer.design.R

/** 顶栏 tab，镜像手机端五个页签（docs/M2-ANDROID.md §10）。 */
private val TvTabs = listOf("首页", "观看", "发现", "搜索", "设置")

/** 左右安全边：真机看 48dp 偏宽，收到 32dp（仍留 overscan 余量）。 */
private val TvSafeEdge = 32.dp

/**
 * TV 端入口：顶部导航 + 五个页面。
 *
 * 仅深色：TV 暗环境观看，不跟手机的双档外观（见概念稿与 UI-DESIGN §5）。
 * 导航是常驻顶栏，DPAD 左右在 tab 间移动焦点，OK 切换；焦点环 2dp 主色、永不隐藏。
 */
@Composable
fun TvApp(onOpenDetail: (String) -> Unit, onPlayItem: (String) -> Unit) {
    val context = LocalContext.current
    // 挂到 holder 上：播放页 Activity 共用同一个仓库（和手机侧 PhoneApp 同款）。
    val repo = remember { DvRepository(context).also { DvRepoHolder.repo = it } }
    val feed = remember { HomeFeed(repo) }
    androidx.compose.runtime.LaunchedEffect(Unit) { repo.connect() }
    // 连接就绪后拉一次聚合 feed；行内是流式填充，不等最慢的源。
    androidx.compose.runtime.LaunchedEffect(repo.ready) { if (repo.ready) feed.load() }
    DvTheme(darkTheme = true) {
        CompositionLocalProvider(LocalDvRepo provides repo) {
            TvRoot(feed, onOpenDetail, onPlayItem)
        }
    }
}

@Composable
private fun TvRoot(feed: HomeFeed, onOpenDetail: (String) -> Unit, onPlayItem: (String) -> Unit) {
    val palette = DvTheme.palette
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var sourcesOpen by rememberSaveable { mutableStateOf(false) }
    // BACK：先收源列表，回到根页再退应用。
    BackHandler(enabled = sourcesOpen) { sourcesOpen = false }
    Column(
        Modifier
            .fillMaxSize()
            .background(palette.background),
    ) {
        TvTopBar(
            selected = tab,
            onSelect = { next ->
                tab = next
                sourcesOpen = false
            },
            onSources = { sourcesOpen = true },
            sourceCount = LocalDvRepo.current.configs.size,
        )
        Box(
            Modifier
                .fillMaxSize()
                .padding(horizontal = TvSafeEdge),
        ) {
            when {
                sourcesOpen -> SourceListPage()
                tab == 0 -> HomeScreen(feed, onOpenDetail, onPlayItem)
                else -> PlaceholderPage(TvTabs[tab])
            }
        }
    }
}

@Composable
private fun TvTopBar(
    selected: Int,
    onSelect: (Int) -> Unit,
    onSources: () -> Unit,
    sourceCount: Int,
) {
    val palette = DvTheme.palette
    val firstTab = remember { FocusRequester() }
    // 启动动画期间窗口还没拿到焦点，直接 requestFocus 会静默失败；
    // 等窗口焦点真正到了再要初始焦点，且只要一次。
    val view = LocalView.current
    androidx.compose.runtime.DisposableEffect(Unit) {
        var requested = false
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus && !requested) {
                requested = true
                firstTab.requestFocus()
            }
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        onDispose { view.viewTreeObserver.removeOnWindowFocusChangeListener(listener) }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = TvSafeEdge, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 应用图标和手机侧同一份（design 模块的 ic_launcher），不再手画。
            Image(
                painter = painterResource(R.drawable.ic_launcher),
                contentDescription = null,
                modifier = Modifier.size(27.dp),
            )
            Spacer(Modifier.width(9.dp))
            Text("DVPlayer", color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(18.dp))
        Row(
            Modifier
                .background(palette.glass, RoundedCornerShape(999.dp))
                .border(1.dp, Color.White.copy(alpha = 0.05f), RoundedCornerShape(999.dp))
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            TvTabs.forEachIndexed { index, label ->
                TvTab(
                    label = label,
                    selected = index == selected,
                    onClick = { onSelect(index) },
                    focusRequester = if (index == 0) firstTab else null,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        // 源入口：聚合首页不埋掉按源浏览，一键直达源列表。
        Box(
            Modifier
                .clickable(onClick = onSources)
                .background(palette.glass, RoundedCornerShape(999.dp))
                .border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(999.dp))
                .padding(horizontal = 15.dp, vertical = 9.dp),
        ) {
            Text("源 $sourceCount", color = palette.subtle, fontSize = 14.sp)
        }
    }
}

/**
 * 单个 tab：选中态用玻璃填充块，焦点态加 2dp 主色环（永不隐藏）+ 提亮文字。
 * 焦点环画在内侧，不占布局空间，聚焦时整行不跳动。
 */
@Composable
private fun TvTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged { focused = it.isFocused }
            // clickable 自带可聚焦：DPAD 移动焦点、OK 触发点击，不用另挂 focusable。
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(
                when {
                    selected -> palette.glassPill
                    focused -> palette.glass
                    else -> Color.Transparent
                },
                shape,
            )
            .then(if (focused) Modifier.border(2.dp, palette.accent, shape) else Modifier)
            .padding(horizontal = 19.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected || focused) palette.text else palette.muted,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

/** B1 骨架页：只放页名，内容按屏实装（概念稿 v3）。 */
@Composable
private fun PlaceholderPage(name: String) {
    val palette = DvTheme.palette
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(name, color = palette.text, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text("B1 骨架 · 内容按屏实装", color = palette.muted, fontSize = 14.sp)
    }
}
