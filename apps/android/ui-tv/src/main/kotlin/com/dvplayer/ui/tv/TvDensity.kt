package com.dvplayer.ui.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/** TV 设计画布逻辑宽度（docs/UI-DESIGN §5：960×540dp 设计画布）。 */
const val TvDesignWidthDp = 960f

/**
 * TV 页面密度归一到 960dp 设计画布：target density = 屏宽 px / 960。
 *
 * TV 界面按 960dp 画布设计（首页四列宫格、Hero、设置页等尺寸都以它校准）。
 * 部分 1080p 盒子系统 density 只有 240（1.5x，逻辑宽 1280dp），不归一的话
 * 字体 / 宫格 / 列表在屏上整体偏小；4K 屏同比例放大。字体缩放沿用系统 fontScale。
 */
@Composable
fun TvDensityScale(content: @Composable () -> Unit) {
    val base = LocalDensity.current
    val widthDp = LocalConfiguration.current.screenWidthDp
    val target = if (widthDp > 0) widthDp * base.density / TvDesignWidthDp else base.density
    CompositionLocalProvider(
        LocalDensity provides Density(density = target, fontScale = base.fontScale),
        content = content,
    )
}
