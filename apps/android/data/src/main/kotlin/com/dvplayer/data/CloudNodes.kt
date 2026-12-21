package com.dvplayer.data

import com.dvplayer.core.CatalogNode
import com.dvplayer.core.SourceConfig
import java.util.Base64

/**
 * 网盘目录节点辅助：目录浏览、详情上溯和旧调用方都共用。
 *
 * 条目 id 由核心拼成 `<sourceId>:d:<raw>:<base64(name)>` 或
 * `<sourceId>:f:<raw>:<base64(name)>`；这里只解码展示 / 目录参数，绝不取直链。
 */
object CloudNodes {
    private val urlDecoder: Base64.Decoder = Base64.getUrlDecoder()

    fun root(config: SourceConfig): CatalogNode =
        CatalogNode.root(config.id, config.name, config.rootId)

    /** 兼容旧入口：从带源前缀的媒体条目 id 还原目录节点。 */
    fun fromItemId(itemId: String, title: String? = null): CatalogNode? {
        val source = itemId.substringBefore(':', "")
        if (source.isEmpty()) return null
        val rest = itemId.substringAfter(':')
        val tag = rest.substringBefore(':', "")
        val raw = rest.substringAfter(':', "").substringBefore(':')
        if ((tag != "d" && tag != "f") || raw.isEmpty()) return null
        val encodedName = rest.split(':').getOrNull(2).orEmpty()
        val name = runCatching {
            String(urlDecoder.decode(encodedName), Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: title ?: raw
        return CatalogNode(
            source = source,
            raw = raw,
            name = name,
            kind = if (tag == "d") "folder" else "video",
            itemId = itemId,
            size = 0,
            modified = 0,
        )
    }

    /** 文件类型分类，用于本地页筛选（与 Windows CloudExplorer 同口径）。 */
    fun fileCategory(node: CatalogNode): String {
        if (node.isFolder) return "folder"
        return when (node.kind) {
            "video", "audio", "image", "subtitle" -> node.kind
            else -> when (node.name.substringAfterLast('.', "").lowercase()) {
                "mp3", "aac", "m4a", "wav", "flac", "ogg", "opus", "ape" -> "audio"
                "bmp", "gif", "heic", "avif" -> "image"
                else -> "other"
            }
        }
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        bytes > 0 -> "%,d B".format(bytes)
        else -> ""
    }

    fun formatModified(seconds: Long): String {
        if (seconds <= 0 || seconds > 253402300799L) return ""
        val formatter = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
        return formatter.format(java.util.Date(seconds * 1000))
    }

    /** 文件信息行：大小 · 修改时间。 */
    fun infoLine(node: CatalogNode): String =
        listOf(formatSize(node.size), formatModified(node.modified))
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
}
