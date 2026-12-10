package com.dvplayer.ui.phone.danmaku

/**
 * 本地弹幕文件导入。
 *
 * 支持三种现有格式：
 * - 弹弹play / 弹幕库 XML（`<d p="…">文本</d>`）；
 * - 弹弹play v2 JSON（`{"comments":[{"p":"…","m":"…"}]}`）；
 * - ASS / SSA 字幕（`Dialogue:` 行；`\move` 当滚动、`\an8` 当顶部、`\an2` 当底部）。
 *
 * 文件读入前由调用方限制大小（系统文件选择器），这里再兜一次上限，
 * 避免几十 MB 的特效字幕把内存打满。导入只在本次播放生效，不写设置。
 */
object DanmakuImport {
    /** 单个导入文件上限。 */
    const val MAX_BYTES = 20L * 1024 * 1024

    /** 解析上限；排版本来只取 1000 条，这里防的是恶意 / 损坏文件。 */
    private const val MAX_COMMENTS = 100_000

    private val tag = Regex("""\{[^}]*\}""")
    private val assColor = Regex("""\\c&H([0-9A-Fa-f]{6})&""")
    private val assSize = Regex("""\\fs(\d+)""")

    fun parse(fileName: String, bytes: ByteArray): List<DanmakuComment> {
        if (bytes.size > MAX_BYTES) throw DanmakuException("文件超过 20 MB，未导入")
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        if (text.isBlank()) throw DanmakuException("文件是空的")

        val ext = fileName.substringAfterLast('.', "").lowercase()
        val comments = when {
            ext == "ass" || ext == "ssa" -> parseAss(text)
            ext == "xml" || text.trimStart().startsWith("<") -> DanmakuParser.parse(text)
            ext == "json" || text.trimStart().startsWith("{") -> DanmakuParser.parse(text)
            text.contains("[Events]", ignoreCase = true) -> parseAss(text)
            else -> DanmakuParser.parse(text)
        }.take(MAX_COMMENTS)

        if (comments.isEmpty()) {
            throw DanmakuException("无法识别的弹幕文件（支持 xml / json / ass）")
        }
        return comments
    }

    private fun parseAss(text: String): List<DanmakuComment> {
        val out = ArrayList<DanmakuComment>()
        for (line in text.lineSequence()) {
            val trimmed = line.trimStart()
            if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
            // 前 9 段是时间 / 样式 / 边距，最后一段是文本；文本里的逗号不算分隔符。
            val fields = trimmed.substringAfter(':').split(",", limit = 10)
            if (fields.size < 10) continue
            val start = assSeconds(fields[1]) ?: continue
            val body = clean(fields[9])
            if (body.isEmpty()) continue

            val mode = when {
                fields[9].contains("\\move(") -> 1
                fields[9].contains("\\an8") -> 5
                fields[9].contains("\\an2") -> 4
                else -> 1
            }
            val color = assColor.find(fields[9])?.groupValues?.get(1)
                ?.toIntOrNull(16)?.let { bgr ->
                    ((bgr and 0xFF) shl 16) or (bgr and 0xFF00) or ((bgr shr 16) and 0xFF)
                } ?: 0xFFFFFF
            val size = assSize.find(fields[9])?.groupValues?.get(1)?.toIntOrNull() ?: 0
            out += DanmakuComment(
                time = start,
                mode = mode,
                size = size.coerceIn(0, 200),
                color = color,
                text = body,
            )
        }
        return out
    }

    /** `h:mm:ss.cc` → 秒。ASS 的时 / 分也可能超过 9 位，按实际段数从右往左读。 */
    private fun assSeconds(raw: String): Double? {
        val parts = raw.trim().split(':')
        if (parts.size !in 2..3) return null
        val seconds = parts.last().replace(',', '.').toDoubleOrNull() ?: return null
        val minutes = parts[parts.size - 2].toDoubleOrNull() ?: return null
        val hours = if (parts.size == 3) parts[0].toDoubleOrNull() ?: return null else 0.0
        return hours * 3600 + minutes * 60 + seconds
    }

    /** 去掉 ASS 样式标签与换行转义，留纯文本给弹幕层。 */
    private fun clean(text: String): String = tag.replace(text, "")
        .replace("\\N", " ")
        .replace("\\n", " ")
        .replace("\r", " ")
        .replace("\n", " ")
        .trim()
}
