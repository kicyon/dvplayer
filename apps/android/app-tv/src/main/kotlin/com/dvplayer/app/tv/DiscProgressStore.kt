package com.dvplayer.app.tv

import android.content.Context
import java.io.File

/**
 * 盘会话的按标题进度存储。
 *
 * 扁平 JSON（filesDir/disc-progress.json）：`"键": [positionMs, durationMs]`。
 * 键语义对齐桌面端 LocalProgressStore：按标题 `iso:<盘名>:mpls<标题 id>`
 * 每标题一条；另有 `iso:<盘名>:main` 作默认标题的续播入口——起播时标题表
 * 还没从内核拿到，定位不到默认标题 id，写按标题进度时当前是默认标题就同
 * 步写 main。
 *
 * 与核心续播文件（local-library-progress-*.json）和 [PlaybackMemory] 分开
 * 存：非盘续播不受影响、老数据不炸；菜单期间的位置不写这里（调用方门控）。
 */
class DiscProgressStore(private val file: File) {

    /** [get] 的返回：[0]=位置毫秒、[1]=时长毫秒；缺记录返回 null。 */
    fun get(key: String): LongArray? = load()[key]

    fun save(key: String, positionMs: Long, durationMs: Long) {
        val entries = LinkedHashMap(load())
        entries[key] = longArrayOf(positionMs, durationMs)
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(serialize(entries))
            if (!tmp.renameTo(file)) {
                file.writeText(serialize(entries))
            }
        }
    }

    private fun load(): LinkedHashMap<String, LongArray> {
        val text = runCatching { file.readText() }.getOrNull() ?: return linkedMapOf()
        return parse(text)
    }

    companion object {
        fun forContext(context: Context): DiscProgressStore =
            DiscProgressStore(File(context.filesDir, "disc-progress.json"))

        /**
         * 盘名：对齐桌面 deviceName 口径——目录取目录名（末段是 BDMV 时取上一
         * 级，`<根>/BDMV` 与 `<根>` 是同一张盘）；文件去扩展名（`X.iso` → `X`）。
         */
        fun discName(path: String, isDirectory: Boolean): String {
            val trimmed = path.trimEnd('/')
            val name = trimmed.substringAfterLast('/')
            if (!isDirectory) return name.substringBeforeLast('.', name)
            val parent = trimmed.substringBeforeLast('/', "")
            return if (name.equals("BDMV", ignoreCase = true) && parent.isNotEmpty()) {
                parent.substringAfterLast('/')
            } else {
                name
            }
        }

        /** 按标题键：`iso:<盘名>:mpls<id>`（id 为 edition-list 的标题 id）。 */
        fun titleKey(discName: String, titleId: Int): String =
            "iso:$discName:mpls$titleId"

        /** 默认标题续播入口键。 */
        fun mainKey(discName: String): String = "iso:$discName:main"

        private fun serialize(entries: Map<String, LongArray>): String {
            val sb = StringBuilder("{\n")
            val keys = entries.keys.toList()
            keys.forEachIndexed { idx, key ->
                val v = entries.getValue(key)
                sb.append("  ").append(escape(key))
                    .append(": [").append(v[0]).append(", ").append(v[1]).append("]")
                sb.append(if (idx < keys.size - 1) ",\n" else "\n")
            }
            sb.append("}\n")
            return sb.toString()
        }

        /** 解析扁平 JSON；坏文件 / 半截 JSON 按空表处理，语法从首个坏点中止、保留已解析前缀。 */
        private fun parse(src: String): LinkedHashMap<String, LongArray> {
            val out = LinkedHashMap<String, LongArray>()
            var i = 0
            fun ws() {
                while (i < src.length && src[i].isWhitespace()) i++
            }
            ws()
            if (i >= src.length || src[i] != '{') return out
            i++
            while (i < src.length) {
                ws()
                when (src[i]) {
                    '}' -> return out
                    ',' -> i++
                    '"' -> {
                        val key = StringBuilder()
                        i++
                        var closed = false
                        while (i < src.length) {
                            when (src[i]) {
                                '"' -> {
                                    i++
                                    closed = true
                                }
                                '\\' -> {
                                    if (i + 1 < src.length) {
                                        key.append(src[i + 1])
                                        i += 2
                                    } else {
                                        i++
                                    }
                                }
                                else -> {
                                    key.append(src[i])
                                    i++
                                }
                            }
                            if (closed) break
                        }
                        if (!closed) return out
                        ws()
                        if (src.getOrNull(i) != ':') return out
                        i++
                        ws()
                        if (src.getOrNull(i) != '[') return out
                        i++
                        val nums = mutableListOf<Long>()
                        while (i < src.length && nums.size < 2) {
                            ws()
                            if (i >= src.length) break
                            if (src[i] == ']') {
                                i++
                                break
                            }
                            if (src[i] == ',') {
                                i++
                                continue
                            }
                            val start = i
                            while (i < src.length &&
                                (src[i].isDigit() || src[i] == '-' || src[i] == '+')
                            ) {
                                i++
                            }
                            val n = src.substring(start, i).toLongOrNull() ?: return out
                            nums += n
                        }
                        if (nums.size == 2) {
                            // 数组收尾括号要消费掉，否则外层循环撞 ']' 提前结束。
                            ws()
                            if (src.getOrNull(i) == ']') i++
                            out[key.toString()] = longArrayOf(nums[0], nums[1])
                        }
                    }
                    else -> return out
                }
            }
            return out
        }

        private fun escape(key: String): String {
            val sb = StringBuilder("\"")
            for (c in key) {
                when (c) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    else -> sb.append(c)
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}