package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.ui.phone.screens.cloud.CloudScrapePreferencesEditor

/**
 * 全局网盘刮削设置：自动刮削偏好、关闭跨源搜索。
 * 单库覆盖值在各媒体库的「刮削设置」里保存；这里只改全局默认与搜索范围开关。
 *
 * 行规格跟设置页基线（[SettingRow] / 弹幕页同款）：行标题 15sp Medium、
 * 说明 12.5sp muted、开关一律胶囊 [DvToggle]；分组标题在卡外（[GroupTitle]）。
 */
@Composable
internal fun CloudScrapeSettingsPage(
    repo: DvRepository,
    onBack: () -> Unit,
) {
    val p = DvTheme.palette
    SettingsSubPage(title = "网盘媒体库与刮削", onBack = onBack) {
        // 编辑器自身按语义分组排卡（自动刮削 / 刮削优先级 / 标题和语言 /
        // 图片质量），组题在卡外，跟设置主页分组同构；保存按钮在页尾。
        item {
            CloudScrapePreferencesEditor(
                repo = repo,
                libraryId = null,
                onSaved = {},
            )
        }
        item { Spacer(Modifier.height(12.dp)) }
        item { GroupTitle("跨源搜索与整合") }
        item { Spacer(Modifier.height(8.dp)) }
        item {
            CardBox {
                val prefs = repo.searchScopePrefs
                var disabled by remember { mutableStateOf(prefs.disableCrossSource) }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .padding(horizontal = DvSpace.CardPad, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("关闭跨源搜索", style = DvType.Body, fontWeight = FontWeight.Medium, color = p.text)
                        Text(
                            "打开后搜索与版本列表只查当前源，不跨源聚合",
                            style = DvType.Caption,
                            color = p.muted,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    DvToggle(disabled) { next ->
                        disabled = next
                        prefs.chooseDisableCrossSource(next)
                    }
                }
            }
        }
    }
}
