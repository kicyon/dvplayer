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
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.data.DvRepository

val LocalRepo = staticCompositionLocalOf<DvRepository> { error("DvRepository 未提供") }

/**
 * 播放页的剧照加载器。
 *
 * 播放页不在 `PhoneApp` 的树里，拿不到 [LocalRepo]；由播放 Activity 把
 * [DvRepository.bitmap] 包成 lambda 提供进来。没提供时剧照退回占位色块。
 */
val LocalStillLoader = staticCompositionLocalOf<(suspend (String) -> android.graphics.Bitmap?)?> { null }

/**
 * 远程海报。
 *
 * 图片要现取：`imageSource(path)` 给出的是带 token 的 URL，只有核心知道怎么拼。
 * 解码结果进 `DvRepository` 的 LruCache：滚回来的卡片先同步查一次缓存，
 * 立刻画出已有位图，不闪一帧占位；未命中才走异步取图。
 */
@Composable
fun RemoteImage(
    path: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    drawPlaceholder: Boolean = true,
) {
    val repo = LocalRepo.current
    val p = DvTheme.palette

    BoxWithConstraints(modifier = modifier) {
        // 按 2 倍显示宽取图（docs/ARCHITECTURE.md 图片尺寸约定，与桌面端一致）：
        // 服务端按这个宽度缩放（飞牛 `?w=`、Emby `maxWidth`），本地解码也按它
        // 做 2 的幂降采样——104dp 的海报不必拉原图再解一张 2000px。
        // 没有确定宽度（少见）时才按原图解码。
        val targetPx = if (constraints.hasBoundedWidth) constraints.maxWidth * 2 else 0
        // 先同步查一次缓存：滚回来的卡片立刻画出已有位图，不闪一帧占位。
        var bitmap by remember(path, targetPx) {
            mutableStateOf<android.graphics.Bitmap?>(
                if (path == null) null else repo.cachedBitmap(path, targetPx),
            )
        }

        val sourceReady = path?.let { repo.imagePathReady(it) } ?: true
        LaunchedEffect(path, targetPx, sourceReady, repo.catalogRevision) {
            if (path == null) {
                bitmap = null
            } else if (sourceReady) {
                bitmap = repo.bitmap(path, targetPx)
            }
        }

        if (bitmap == null) {
            // 占位渐变只在没图时画：图加载完还留着这层，每帧多一次整块渐变绘制。
            Box(
                Modifier
                    .fillMaxSize()
                    .then(
                        if (drawPlaceholder) {
                            Modifier.background(Brush.linearGradient(listOf(p.surfaceAlt, p.surface)))
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(
                    glyph = DvGlyph.Media,
                    tint = p.faint.copy(alpha = 0.32f),
                    sizeDp = 18,
                )
            }
        }
        bitmap?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
            )
        }
    }
}
