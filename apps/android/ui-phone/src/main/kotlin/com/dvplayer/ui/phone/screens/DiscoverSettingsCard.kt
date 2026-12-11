package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import android.widget.Toast
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.discover.DiscoverApi
import com.dvplayer.ui.phone.ui.SoftButton
import kotlinx.coroutines.launch

/** 发现页的外部服务设置：TMDB Key / 代理、MoviePilot 地址 / Token。 */
@Composable
fun DiscoverSettingsCard(prefs: DiscoverPrefs) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf(prefs.tmdbApiKey) }
    var proxy by remember { mutableStateOf(prefs.tmdbProxy) }
    var url by remember { mutableStateOf(prefs.moviePilotUrl) }
    var token by remember { mutableStateOf(prefs.moviePilotToken) }

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text("发现页的数据源", style = DvType.CardTitle, color = p.text)
        Text(
            "TMDB Key 留空就只显示豆瓣；代理只给 TMDB 用。",
            style = DvType.Micro,
            color = p.faint,
            modifier = Modifier.padding(top = 3.dp),
        )

        Field("TMDB API Key（v3）", key) { key = it }
        Field("TMDB 代理（可留空）", proxy) { proxy = it }
        Field("MoviePilot 地址", url) { url = it }
        Field("MoviePilot API Token", token, isSecret = true) { token = it }

        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SoftButton(
                text = "保存",
                glyph = DvGlyph.Check,
                onClick = {
                    prefs.saveTmdb(key, proxy)
                    prefs.savePilot(url, token)
                    Toast.makeText(context, "已保存", Toast.LENGTH_SHORT).show()
                },
            )
            SoftButton(
                text = "测试 MoviePilot",
                glyph = DvGlyph.Link,
                onClick = {
                    scope.launch {
                        val error = DiscoverApi.checkPilot(prefs)
                        Toast.makeText(
                            context,
                            error ?: "连接正常",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }
    }
}

/**
 * 和「添加媒体源」里的输入框保持同一套尺寸：标签 11sp、正文 12sp、9dp 圆角。
 * Material3 默认正文是 16sp，放在设置卡片里会明显比旁边的文字大一号。
 */
@Composable
private fun Field(
    label: String,
    value: String,
    isSecret: Boolean = false,
    onChange: (String) -> Unit,
) {
    val p = DvTheme.palette
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        label = { Text(label, style = DvType.Micro, color = p.faint) },
        textStyle = DvType.Caption.copy(color = p.text),
        visualTransformation = if (isSecret) {
            PasswordVisualTransformation()
        } else {
            androidx.compose.ui.text.input.VisualTransformation.None
        },
        shape = androidx.compose.foundation.shape.RoundedCornerShape(9.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
}
