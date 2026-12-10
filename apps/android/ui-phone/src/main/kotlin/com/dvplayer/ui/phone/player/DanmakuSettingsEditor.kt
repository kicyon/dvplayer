package com.dvplayer.ui.phone.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.DanmakuFont
import com.dvplayer.core.DanmakuSettings
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple

/**
 * 弹幕「显示设置」：设置页与播放页面板共用同一份控件。
 *
 * 每一项都能加减、能单独重置（值回到默认时重置按钮隐藏）；改完立即写设置，
 * 播放中由会话重新排版，不联网。
 */
@Composable
fun DanmakuSettingsEditor(
    settings: DanmakuSettings,
    onChange: (DanmakuSettings) -> Unit,
    modifier: Modifier = Modifier,
    onResetAll: (() -> Unit)? = null,
) {
    val p = DvTheme.palette
    Column(modifier = modifier.fillMaxWidth()) {
        StepperRow(
            "延迟",
            settings.delaySeconds,
            DanmakuSettings.MIN_DELAY,
            DanmakuSettings.MAX_DELAY,
            DanmakuSettings.STEP_DELAY,
            "${settings.delaySeconds} 秒",
            default = 0,
        ) { onChange(settings.copy(delaySeconds = it)) }
        StepperRow(
            "字号",
            settings.fontPercent,
            DanmakuSettings.MIN_FONT,
            DanmakuSettings.MAX_FONT,
            DanmakuSettings.STEP_FONT,
            "${settings.fontPercent}%",
            default = 100,
        ) { onChange(settings.copy(fontPercent = it)) }
        StepperRow(
            "描边",
            settings.strokeWidth,
            DanmakuSettings.MIN_STROKE,
            DanmakuSettings.MAX_STROKE,
            DanmakuSettings.STEP_STROKE,
            if (settings.strokeWidth == 0) "无" else "${settings.strokeWidth}",
            default = 2,
        ) { onChange(settings.copy(strokeWidth = it)) }
        StepperRow(
            "行距",
            settings.lineSpacingPercent,
            DanmakuSettings.MIN_LINE_SPACING,
            DanmakuSettings.MAX_LINE_SPACING,
            DanmakuSettings.STEP_LINE_SPACING,
            "${settings.lineSpacingPercent}%",
            default = 100,
        ) { onChange(settings.copy(lineSpacingPercent = it)) }
        StepperRow(
            "速度",
            settings.speedPercent,
            DanmakuSettings.MIN_SPEED,
            DanmakuSettings.MAX_SPEED,
            DanmakuSettings.STEP_SPEED,
            "${settings.speedPercent}%",
            default = 100,
        ) { onChange(settings.copy(speedPercent = it)) }
        StepperRow(
            "不透明度",
            settings.opacityPercent,
            DanmakuSettings.MIN_OPACITY,
            DanmakuSettings.MAX_OPACITY,
            DanmakuSettings.STEP_OPACITY,
            "${settings.opacityPercent}%",
            default = 100,
        ) { onChange(settings.copy(opacityPercent = it)) }
        StepperRow(
            "显示区域",
            settings.areaPercent,
            DanmakuSettings.MIN_AREA,
            DanmakuSettings.MAX_AREA,
            DanmakuSettings.STEP_AREA,
            if (settings.areaPercent == 100) "全屏" else "${settings.areaPercent}%",
            default = 50,
        ) { onChange(settings.copy(areaPercent = it)) }
        StepperRow(
            "行数",
            settings.lanes,
            0,
            DanmakuSettings.MAX_LANES,
            DanmakuSettings.STEP_LANES,
            if (settings.lanes == 0) "自动" else "${settings.lanes} 行",
            default = 0,
        ) { onChange(settings.copy(lanes = it)) }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "字体",
                color = p.text,
                fontSize = DvType.Caption.fontSize,
                modifier = Modifier.width(56.dp),
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DanmakuFont.entries.forEach { font ->
                    val selected = settings.font == font
                    Text(
                        text = font.label,
                        color = if (selected) p.accentInk else p.muted,
                        fontSize = DvType.Micro.fontSize,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (selected) p.accent.copy(alpha = 0.18f)
                                else Color.White.copy(alpha = 0.06f),
                            )
                            .clickableNoRipple { onChange(settings.copy(font = font)) }
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "类型",
                color = p.text,
                fontSize = DvType.Caption.fontSize,
                modifier = Modifier.width(56.dp),
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TypeChip("浮动", settings.showFloating) {
                    onChange(settings.copy(showFloating = it))
                }
                TypeChip("顶部", settings.showTop) {
                    onChange(settings.copy(showTop = it))
                }
                TypeChip("底部", settings.showBottom) {
                    onChange(settings.copy(showBottom = it))
                }
            }
        }

        if (onResetAll != null) {
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Text(
                    text = "恢复显示默认",
                    color = p.accentInk,
                    fontSize = DvType.Micro.fontSize,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickableNoRipple(onResetAll)
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun TypeChip(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    Text(
        text = label,
        color = if (on) p.accentInk else p.muted,
        fontSize = DvType.Micro.fontSize,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (on) p.accent.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.06f))
            .clickableNoRipple { onChange(!on) }
            .padding(horizontal = 9.dp, vertical = 4.dp),
    )
}

/** 一行「名称 − 值 +」；值不为默认时右侧出现重置按钮。 */
@Composable
private fun StepperRow(
    label: String,
    value: Int,
    min: Int,
    max: Int,
    step: Int,
    valueText: String,
    default: Int,
    onChange: (Int) -> Unit,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = p.text,
            fontSize = DvType.Caption.fontSize,
            modifier = Modifier.width(56.dp),
        )
        Spacer(Modifier.weight(1f))
        StepButton("−", enabled = value > min) { onChange((value - step).coerceAtLeast(min)) }
        Text(
            text = valueText,
            color = p.muted,
            fontSize = DvType.Micro.fontSize,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.width(58.dp),
        )
        StepButton("+", enabled = value < max) { onChange((value + step).coerceAtMost(max)) }
        Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) {
            if (value != default) {
                Text(
                    text = "↺",
                    color = p.faint,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickableNoRipple { onChange(default) }
                        .padding(3.dp),
                )
            }
        }
    }
}

@Composable
private fun StepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    val p = DvTheme.palette
    val base = Modifier
        .height(24.dp)
        .width(24.dp)
        .clip(RoundedCornerShape(6.dp))
        .background(Color.White.copy(alpha = if (enabled) 0.08f else 0.03f))
        .border(0.5.dp, Color.White.copy(alpha = 0.12f), CircleShape)
    Box(
        modifier = if (enabled) base.clickableNoRipple(onClick) else base,
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (enabled) p.text else p.faint,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
