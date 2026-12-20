package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.ui.phone.screens.cloud.CloudScrapePreferencesEditor

/**
 * 全局网盘刮削设置：自动刮削偏好、关闭跨源搜索。
 * 单库覆盖值在各媒体库的「刮削设置」里保存；这里只改全局默认与搜索范围开关。
 */
@Composable
internal fun CloudScrapeSettingsPage(
    repo: DvRepository,
    onBack: () -> Unit,
) {
    val p = DvTheme.palette
    SettingsSubPage(title = "网盘媒体库与刮削", onBack = onBack) {
        item {
            CardBox {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                    Text("全局刮削偏好", style = DvType.CardTitle, color = p.text)
                    CloudScrapePreferencesEditor(
                        repo = repo,
                        libraryId = null,
                        onSaved = {},
                    )
                }
            }
        }
        item {
            CardBox {
                val prefs = repo.searchScopePrefs
                var disabled by remember { mutableStateOf(prefs.disableCrossSource) }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("关闭跨源搜索", style = DvType.Body, color = p.text)
                        Text(
                            "打开后搜索与版本列表只查当前源，不跨源聚合",
                            style = DvType.Micro,
                            color = p.faint,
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
