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

/**
 * 播放层的加载 / 缓冲状态（淡入淡出）：轻量转圈形态——中央一圈细环 +
 * 一行小字，不套玻璃胶囊（2026-12 调整：大胶囊块头大、太抢眼，观感像
 * 补丁，改成贴近主流播放器的轻量转圈）。
 * - 打开阶段 / 切内核：[dim] 压暗底下的旧画面；
 * - 准备 / 起播 / 播放中缓冲：三态同一组件，观感一致。
 *
 * [retry] 非空时在小字下方露一枚轻量「重试」文字钮（无胶囊底）：起播
 * 加载超慢（软提示）时用，用户不必干等——重跑取数，不退出播放页。
 */
@Composable
fun PlayerBufferingOverlay(
    visible: Boolean,
    text: String,
    modifier: Modifier = Modifier,
    dim: Boolean = false,
    dimAlpha: Float = 0.78f,
    retry: (() -> Unit)? = null,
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
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 转圈收进规格档：底栏图标 22、主播放钮 24，这里 28 只大
                // 一档；stroke 2dp 细环，颜色走 OnImage 白族（轨道更淡）。
                PlayerBufferingSpinner(
                    size = 28.dp,
                    strokeWidth = 2.dp,
                    color = DvOnImage.Icon,
                )
                Text(
                    text = text,
                    color = DvOnImage.Secondary,
                    fontSize = DvType.Micro.fontSize,
                    lineHeight = 12.sp,
                )
                if (retry != null) {
                    // 轻量重试：纯文字钮，命中区靠 padding 补（Micro 档小字
                    // 本身偏小）；波纹裁进胶囊圆角，不带玻璃底。
                    Text(
                        text = "重试",
                        color = DvOnImage.Primary,
                        fontSize = DvType.Micro.fontSize,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(DvRadius.Capsule))
                            .clickable(onClick = retry)
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

/**
 * 播放中失败（起播失败、流断了、解码不了）时盖在画面上的提示。
 *
 * 播放页是单屏状态机：打开失败 / 加载失败也盖这一层，不整页换页——底下
 * 始终留着播放器壳（顶栏关闭可点），给「重试」和「返回」两条路，retry
 * 不会退出播放页。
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
                color = DvOnImage.Primary,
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
                    color = DvOnImage.Primary,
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
