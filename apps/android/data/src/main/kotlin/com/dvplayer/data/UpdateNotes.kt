package com.dvplayer.data

/** 更新弹层里的一行说明：正文，或 Release 正文里的分组标题。 */
data class NoteLine(val text: String, val heading: Boolean)

/**
 * Release 正文 → 更新弹层里的行。
 *
 * 去掉 `#` 标题符号和 `- ` / `* ` 列表符号；正文里的第一行总标题「更新内容」
 * 在弹层里是重复信息，直接丢掉；空行与 `---` 不占位置。markdown 的软换行
 * （缩进续行、不以列表符开头）并回上一条，否则会被拆成另一个圆点条目。
 * 手机与 TV 的更新弹层共用这一份解析。最多留 [maxLines] 行。
 */
fun notesLines(raw: String, maxLines: Int = 40): List<NoteLine> {
    val result = mutableListOf<NoteLine>()
    raw.lineSequence().forEach { rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line == "---") return@forEach
        if (line.startsWith("#")) {
            result += NoteLine(line.trimStart('#').trim(), heading = true)
            return@forEach
        }
        val isItem = line.startsWith("- ") || line.startsWith("* ")
        val text = line.removePrefix("- ").removePrefix("* ").trim()
        if (text.isEmpty()) return@forEach
        // 缩进的续行（markdown 软换行）并回上一条；不缩进的「感谢使用」这类独立段落另起一行。
        val indented = rawLine.firstOrNull()?.isWhitespace() == true
        val last = result.lastOrNull()
        if (indented && !isItem && last != null && !last.heading) {
            result[result.lastIndex] = last.copy(text = joinSoftLine(last.text, text))
        } else {
            result += NoteLine(text, heading = false)
        }
    }
    val body = if (result.firstOrNull()?.let { it.heading && it.text == "更新内容" } == true) {
        result.drop(1)
    } else {
        result
    }
    return body.take(maxLines)
}

/**
 * 软换行拼接：只在两侧都是 ASCII 字母 / 数字时补一个空格。
 *
 * 中文断行（「…与音量，」+「双击暂停…」，甚至「…显示给用」+「户。」）直接接上；
 * 无条件补空格会在中文标点后多出一个空格。
 */
fun joinSoftLine(left: String, right: String): String {
    fun chatty(ch: Char?) = ch != null && ch.code < 128 && ch.isLetterOrDigit()
    return if (chatty(left.lastOrNull()) && chatty(right.firstOrNull())) "$left $right" else left + right
}