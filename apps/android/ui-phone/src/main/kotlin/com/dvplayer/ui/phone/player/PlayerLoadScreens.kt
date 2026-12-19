package com.dvplayer.ui.phone.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.DvOnImage
import com.dvplayer.design.dvSafeTopPadding

private val titleColor = Color(0xFFF5F5F8)
private val bodyColor = DvOnImage.Secondary

/**
 * 缓冲 / 加载动画：一圈淡轨道 + 旋转的高亮弧（与桌面端转圈同义）。
 * 纯 Canvas 绘制，不依赖系统 ProgressView，横竖屏和低端机都一致。
 */
@Composable
fun PlayerBufferingSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    strokeWidth: Dp = 2.dp,
    color: Color = Color.White,
) {
    val transition = rememberInfiniteTransition(label = "playerBuffering")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "playerBufferingAngle",
    )
    Canvas(modifier = modifier.size(size)) {
        val stroke = strokeWidth.toPx()
        val inset = stroke / 2f
        val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
        drawArc(
            color = color.copy(alpha = 0.18f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke),
        )
        drawArc(
            color = color.copy(alpha = 0.92f),
            startAngle = angle,
            sweepAngle = 105f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}

/** 播放页的缓冲 / 加载胶囊：深色玻璃底 + 转圈 + 文案。 */
@Composable
fun PlayerBufferingPill(
    text: String,
    modifier: Modifier = Modifier,
    large: Boolean = false,
) {
    val shape = RoundedCornerShape(DvRadius.Capsule)
    Row(
        modifier = modifier
            .clip(shape)
            .background(Color(0xCC101014))
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .padding(
                horizontal = if (large) 20.dp else 18.dp,
                vertical = if (large) 14.dp else 11.dp,
            ),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlayerBufferingSpinner(size = if (large) 22.dp else 18.dp)
        Text(
            text = text,
            color = Color.White.copy(alpha = 0.92f),
            fontSize = if (large) DvType.CardTitle.fontSize else DvType.Caption.fontSize,
            fontWeight = FontWeight.Medium,
        )
    }
}

/**
 * 播放层的加载 / 缓冲状态（淡入淡出）：
 * - 打开阶段 / 切内核：压暗底下的旧画面，中间是大胶囊；
 * - 播放中等缓存：只浮小胶囊，不盖画面也不藏控制条。
 */
@Composable
fun PlayerBufferingOverlay(
    visible: Boolean,
    text: String,
    modifier: Modifier = Modifier,
    dim: Boolean = false,
    dimAlpha: Float = 0.78f,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(durationMillis = 180)),
        exit = fadeOut(tween(durationMillis = 260)),
        modifier = modifier.fillMaxSize(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (dim) Modifier.background(Color.Black.copy(alpha = dimAlpha))
                    else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            PlayerBufferingPill(text = text, large = dim)
        }
    }
}

/**
 * 真实条目打开阶段：直接进播放器壳（黑底 + 顶栏 + 上下压暗），中间是带转圈的
 * 加载胶囊。等 `Load.Ready` 后交叉淡入真正的播放页；界面不再是单独的
 * 「正在连接源」页，加载也不会有硬切。
 */
@Composable
fun PlayerLoadingScreen(
    text: String = "正在加载…",
    title: String? = null,
    onBack: (() -> Unit)? = null,
) {
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        PlayerScrim(top = true, modifier = Modifier.align(Alignment.TopCenter))
        PlayerScrim(top = false, modifier = Modifier.align(Alignment.BottomCenter))
        if (onBack != null) {
            PlayerTopBar(
                title = title?.takeIf { it.isNotBlank() } ?: "正在播放",
                onBack = onBack,
                onPip = {},
                onSettings = {},
                showActions = false,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .dvSafeTopPadding(),
            )
        }
        PlayerBufferingPill(
            text = text,
            large = true,
            modifier = Modifier.align(Alignment.Center),
        )
    }
}

/**
 * 打开失败。
 *
 * 播放页是壳层最深处出错的地方，这里必须把**原始错误**露出来（源没连上、
 * 路径过期、解码器不支持），否则只能去翻 logcat。
 */
@Composable
fun PlayerErrorScreen(message: String, onBack: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().background(Color(0xFF141419)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "无法打开播放页",
                color = titleColor,
                fontSize = DvType.SectionTitle.fontSize,
                fontWeight = FontWeight.SemiBold,
            )
            Text(text = message, color = bodyColor, fontSize = DvType.Caption.fontSize, lineHeight = 18.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                text = "返回",
                color = DvTheme.palette.accentInk,
                fontSize = DvType.CardTitle.fontSize,
                modifier = Modifier
                    .clickable(onClick = onBack)
                    .padding(vertical = 8.dp),
            )
        }
    }
}

/**
 * 播放中失败（起播失败、流断了、解码不了）时盖在画面上的提示。
 *
 * 和 [PlayerErrorScreen] 的区别：那一个是「播放页都没打开」，这个是
 * 「页在、内核打不开这个片」。所以不整页换掉，只压一层深色蒙层，下面还留着
 * 上一帧画面；给「重试」和「返回」两条路，retry 不会退出播放页。
 */
@Composable
fun PlayerPlaybackErrorOverlay(
    message: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xE6000000))
            // 蒙层吃掉点击，别让手势漏到下面的播放区（误触 seek / 暂停）。
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {},
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "播放失败",
                color = titleColor,
                fontSize = DvType.SectionTitle.fontSize,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = message,
                color = bodyColor,
                fontSize = DvType.Caption.fontSize,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "重试",
                    color = p.onAccent,
                    fontSize = DvType.CardTitle.fontSize,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(DvRadius.Poster))
                        .background(p.accent)
                        .clickable(onClick = onRetry)
                        .padding(horizontal = 26.dp, vertical = 11.dp),
                )
                Text(
                    text = "返回",
                    color = titleColor,
                    fontSize = DvType.CardTitle.fontSize,
                    modifier = Modifier
                        .clip(RoundedCornerShape(DvRadius.Poster))
                        .background(Color.White.copy(alpha = 0.10f))
                        .clickable(onClick = onBack)
                        .padding(horizontal = 22.dp, vertical = 11.dp),
                )
            }
        }
    }
}
