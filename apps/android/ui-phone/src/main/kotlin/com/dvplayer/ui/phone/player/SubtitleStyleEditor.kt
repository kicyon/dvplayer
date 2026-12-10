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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.SubtitleColor
import com.dvplayer.core.SubtitlePreset
import com.dvplayer.core.SubtitleStyle
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple

/**
 * 三端同一套字幕外观控件：设置页和播放页「字幕样式」共用。
 * 直播 / 预览没有字幕时也会显示，但只在真正有字幕时看得出效果。
 */
@Composable
fun SubtitleStyleEditor(
    style: SubtitleStyle,
    onStyleChange: (SubtitleStyle) -> Unit,
    modifier: Modifier = Modifier,
    onReset: (() -> Unit)? = null,
) {
    val p = DvTheme.palette
    Column(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("预设", color = p.text, fontSize = DvType.Caption.fontSize)
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SubtitlePreset.entries.forEach { preset ->
                    val selected = style.preset == preset
                    Text(
                        text = preset.label,
                        color = if (selected) p.accentInk else p.muted,
                        fontSize = DvType.Micro.fontSize,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (selected) p.accent.copy(alpha = 0.18f)
                                else Color.White.copy(alpha = 0.06f),
                            )
                            .clickableNoRipple { onStyleChange(style.applying(preset)) }
                            .padding(horizontal = 11.dp, vertical = 5.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        FontRow(style, onStyleChange)
        Spacer(Modifier.height(4.dp))
        SwitchRow("粗体", style.bold) { onStyleChange(style.copy(bold = it)) }

        StyleSlider(
            "字号", style.size, SubtitleStyle.MIN_SIZE, SubtitleStyle.MAX_SIZE,
            "${(style.size * 100).toInt()}%",
        ) { onStyleChange(style.copy(size = it)) }
        StyleSlider(
            "不透明度", style.opacity, SubtitleStyle.MIN_OPACITY, SubtitleStyle.MAX_OPACITY,
            "${(style.opacity * 100).toInt()}%",
        ) { onStyleChange(style.copy(opacity = it)) }
        StyleSlider(
            "位置", style.position, 0.0, 100.0, "${style.position.toInt()}",
        ) { onStyleChange(style.copy(position = it)) }

        SectionDivider()
        Text("描边", color = p.text, fontSize = DvType.Caption.fontSize)
        Spacer(Modifier.height(6.dp))
        StyleSlider(
            "描边大小", style.outlineSize, 0.0, SubtitleStyle.MAX_OUTLINE_SIZE,
            "%.1f".format(style.outlineSize),
        ) { onStyleChange(style.copy(outlineSize = it)) }
        ColorRow(
            title = "描边颜色",
            colors = SubtitleStyle.outlinePalette,
            selected = style.outlineColor,
        ) { onStyleChange(style.copy(outlineColor = it)) }

        SectionDivider()
        Text("阴影", color = p.text, fontSize = DvType.Caption.fontSize)
        Spacer(Modifier.height(6.dp))
        StyleSlider(
            "阴影位置", style.shadowOffset, 0.0, SubtitleStyle.MAX_SHADOW_OFFSET,
            "%.1f".format(style.shadowOffset),
        ) { onStyleChange(style.copy(shadowOffset = it)) }
        StyleSlider(
            "阴影柔和度", style.shadowSize, 0.0, SubtitleStyle.MAX_SHADOW_SIZE,
            "%.1f".format(style.shadowSize),
        ) { onStyleChange(style.copy(shadowSize = it)) }
        ColorRow(
            title = "阴影颜色",
            colors = SubtitleStyle.shadowPalette,
            selected = style.shadowColor,
        ) { onStyleChange(style.copy(shadowColor = it)) }

        Spacer(Modifier.height(4.dp))
        SwitchRow("覆盖 ASS 样式", style.assOverride) { onStyleChange(style.copy(assOverride = it)) }
        Text(
            text = "字号缩放对 mpv 内核生效；Media3 内核下内嵌 ASS 的字号以脚本自带为准。" +
                "打开「覆盖 ASS 样式」后字体、粗体、颜色、描边和阴影也会强制套用。",
            color = p.faint,
            fontSize = 10.sp,
            lineHeight = 14.sp,
        )

        SectionDivider()
        Text("辅字幕", color = p.text, fontSize = DvType.Caption.fontSize)
        Spacer(Modifier.height(6.dp))
        StyleSlider(
            "辅字幕字号",
            style.secondaryRatio,
            SubtitleStyle.MIN_SECONDARY_RATIO,
            SubtitleStyle.MAX_SECONDARY_RATIO,
            "${(style.secondaryRatio * 100).toInt()}%",
        ) { onStyleChange(style.copy(secondaryRatio = it)) }
        StyleSlider(
            "辅字幕位置", style.secondaryPosition, 0.0, 100.0,
            "${style.secondaryPosition.toInt()}",
        ) { onStyleChange(style.copy(secondaryPosition = it)) }

        if (onReset != null) {
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Text(
                    text = "恢复默认",
                    color = p.accentInk,
                    fontSize = DvType.Caption.fontSize,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickableNoRipple(onReset)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun FontRow(style: SubtitleStyle, onStyleChange: (SubtitleStyle) -> Unit) {
    val p = DvTheme.palette
    var open by remember { mutableStateOf(false) }
    val label = SubtitleStyle.fontOptions.firstOrNull { it.id == style.font }?.label ?: "系统默认"
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickableNoRipple { open = true }
                .padding(vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("字体", color = p.text, fontSize = DvType.Caption.fontSize)
            Spacer(Modifier.weight(1f))
            Text(label, color = p.muted, fontSize = DvType.Micro.fontSize)
            Spacer(Modifier.width(6.dp))
            Text("›", color = p.faint, fontSize = 14.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SubtitleStyle.fontOptions.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label, fontSize = DvType.Caption.fontSize) },
                    onClick = {
                        open = false
                        onStyleChange(style.copy(font = option.id))
                    },
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = p.text, fontSize = DvType.Caption.fontSize)
        Spacer(Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun StyleSlider(
    label: String,
    value: Double,
    min: Double,
    max: Double,
    valueText: String,
    onChange: (Double) -> Unit,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = p.text,
            fontSize = DvType.Micro.fontSize,
            modifier = Modifier.width(64.dp),
        )
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.toDouble()) },
            valueRange = min.toFloat()..max.toFloat(),
            colors = SliderDefaults.colors(
                thumbColor = p.accentInk,
                activeTrackColor = p.accent,
            ),
            modifier = Modifier.weight(1f),
        )
        Text(
            text = valueText,
            color = p.muted,
            fontSize = DvType.Micro.fontSize,
            modifier = Modifier.width(42.dp),
        )
    }
}

@Composable
private fun ColorRow(
    title: String,
    colors: List<String>,
    selected: String,
    onPick: (String) -> Unit,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = p.text, fontSize = DvType.Micro.fontSize)
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            colors.forEach { hex ->
                val color = SubtitleColor.parse(hex)
                val fill = color?.let { Color(it.argb) } ?: p.faint
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(fill)
                        .border(
                            width = if (hex == selected) 1.5.dp else 1.dp,
                            color = if (hex == selected) p.text else Color.White.copy(alpha = 0.16f),
                            shape = CircleShape,
                        )
                        .clickableNoRipple { onPick(hex) },
                    contentAlignment = Alignment.Center,
                ) {
                    if (hex == selected) {
                        Text(
                            text = "✓",
                            color = if ((color?.luminance ?: 255.0) > 150) Color.Black else Color.White,
                            fontSize = 9.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionDivider() {
    val p = DvTheme.palette
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp).height(1.dp).background(p.divider))
}
