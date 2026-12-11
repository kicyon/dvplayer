package com.dvplayer.ui.phone.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.discover.DiscoverApi
import com.dvplayer.data.discover.DiscoverItem

/**
 * 发现页专用的图片加载器。
 *
 * 不能直接用 [RemoteImage]：豆瓣图片要带 Referer、TMDB 要走专用代理，
 * 而 RemoteImage 只会走媒体源那套取图。解码结果缓存在 [DiscoverApi] 里。
 */
@Composable
fun DiscoverImage(
    item: DiscoverItem?,
    prefs: DiscoverPrefs,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    preferBackdrop: Boolean = false,
) {
    val p = DvTheme.palette
    BoxWithConstraints(modifier = modifier) {
        val targetPx = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
        // 资料页的大图才要 backdrop；卡片一律用海报，目标宽度决定了解码尺寸。
        val width = if (preferBackdrop && targetPx > 200) targetPx * 2 else targetPx
        // 先同步查一次缓存：滚回来的卡片立刻画出已有位图，不闪一帧占位。
        var bitmap by remember(
            item?.id, item?.poster, item?.backdrop, width, prefs.tmdbProxy,
        ) { mutableStateOf(item?.let { DiscoverApi.cachedImage(it, width) }) }
        LaunchedEffect(
            item?.id, item?.poster, item?.backdrop, width, prefs.tmdbProxy,
        ) {
            if (item == null) {
                bitmap = null
                return@LaunchedEffect
            }
            if (bitmap == null) bitmap = DiscoverApi.image(item, width, prefs)
        }
        if (bitmap == null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Brush.linearGradient(listOf(p.surfaceAlt, p.surface))),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(DvGlyph.Media, tint = p.faint.copy(alpha = 0.32f), sizeDp = 20)
            }
        } else {
            Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
            )
        }
    }
}
