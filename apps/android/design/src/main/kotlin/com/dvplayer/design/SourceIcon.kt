package com.dvplayer.design

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 源种类图标。
 *
 * 和桌面端打包的是同一份图（仓库 `assets/sources/<kind>.png`，`scripts/make-source-icons.py`
 * 生成）：飞牛牛头 / Emby / Jellyfin / Plex / 115 / 夸克用官方标志，本地 /
 * SMB / NFS / WebDAV / STRM / 自定义 / IPTV 各有一个通用标记。
 * 图本身是 128×128 的圆角方块，直接缩放，不再裁圆角、不叠底色、不改色。
 *
 * 种类别名和桌面 `SourceIcon.name` 一致：`feiniu → fnos`、`cifs → smb`，不认识的回退本地。
 */
@Composable
fun SourceIcon(
    kind: String,
    size: Dp,
    modifier: Modifier = Modifier,
    iconPng: String? = null,
) {
    val custom = remember(iconPng) {
        iconPng?.takeIf { it.isNotBlank() }?.let { encoded ->
            runCatching {
                val bytes = Base64.decode(encoded, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
    }
    if (custom != null) {
        Image(
            bitmap = custom.asImageBitmap(),
            contentDescription = null,
            modifier = modifier.size(size),
        )
    } else {
        Image(
            painter = painterResource(sourceIconRes(kind)),
            contentDescription = null,
            modifier = modifier.size(size),
        )
    }
}

private fun sourceIconRes(kind: String): Int = when (kind.lowercase()) {
    "fnos", "feiniu" -> R.drawable.source_fnos
    "emby" -> R.drawable.source_emby
    "jellyfin" -> R.drawable.source_jellyfin
    "plex" -> R.drawable.source_plex
    "p115" -> R.drawable.source_p115
    "quark" -> R.drawable.source_quark
    "smb", "cifs" -> R.drawable.source_smb
    "nfs" -> R.drawable.source_nfs
    "webdav" -> R.drawable.source_webdav
    "strm" -> R.drawable.source_strm
    "custom" -> R.drawable.source_custom
    "iptv" -> R.drawable.source_iptv
    else -> R.drawable.source_local
}
