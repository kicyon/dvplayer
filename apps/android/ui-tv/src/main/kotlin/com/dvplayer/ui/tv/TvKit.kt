package com.dvplayer.ui.tv

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.design.SourceIcon

/** TV 屏幕用的仓库实例，TvApp 根节点提供。 */
val LocalDvRepo = staticCompositionLocalOf<DvRepository> { error("DvRepository 未提供") }

/**
 * 海报 / 剧照：走仓库的位图缓存（本地路径与远程 URL 都由仓库处理）。
 * 没图时露卡片底色，布局不塌。
 */
@Composable
fun TvImage(
    path: String?,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(10.dp),
    widthPx: Int = 320,
) {
    val palette = DvTheme.palette
    val repo = LocalDvRepo.current
    var bitmap by remember(path) { mutableStateOf<Bitmap?>(null) }
    androidx.compose.runtime.LaunchedEffect(path) {
        bitmap = repo.bitmap(path, widthPx)
    }
    Box(modifier.clip(shape).background(palette.surfaceAlt)) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bmp.asImageBitmap(),
                null,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

/**
 * 焦点环：2dp 主色描边、永不隐藏（UI-DESIGN §5）。
 * 描边画在内侧不占布局空间，聚焦时整行不跳动。
 */
@Composable
fun Modifier.tvFocusRing(focused: Boolean, shape: Shape = RoundedCornerShape(10.dp)): Modifier {
    val palette = DvTheme.palette
    return if (focused) border(2.dp, palette.accent, shape) else this
}

/** 源徽标：品牌图标 + 源名称（同手机侧 SourceIcon），聚合卡片用它标出处。 */
@Composable
fun SourceBadge(sourceId: String, modifier: Modifier = Modifier) {
    val repo = LocalDvRepo.current
    val cfg = repo.configs.firstOrNull { it.id == sourceId }
    Row(
        modifier
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(5.dp))
            .padding(horizontal = 5.dp, vertical = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SourceIcon(cfg?.kind.orEmpty(), 14.dp)
        Spacer(Modifier.width(4.dp))
        Text(
            cfg?.name?.takeIf { it.isNotBlank() } ?: "源",
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 72.dp),
        )
    }
}
