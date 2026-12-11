package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/**
 * 搜索页的本地状态：最近搜索过的词。
 *
 * 规则和桌面端一致：最新在前、忽略大小写去重、最多 [LIMIT] 条。
 * 单独一份 SharedPreferences（`dv_search`），不碰其它偏好。
 */
class SearchPrefs(context: Context) {

    companion object {
        private const val FILE = "dv_search"
        private const val KEY_HISTORY = "history"
        /** 分隔符：关键词里几乎不可能出现 NUL。 */
        private const val SEP = "\u0000"
        const val LIMIT = 10

        /**
         * 纯逻辑，方便单测：新词放到最前，忽略大小写去重；
         * 同时把比新词短、且是新词前缀的旧词去掉（打字过程中的中间态）。
         */
        fun merge(history: List<String>, raw: String): List<String> {
            val word = raw.trim()
            if (word.isEmpty()) return history
            return buildList {
                add(word)
                history.forEach { old ->
                    if (old.equals(word, ignoreCase = true)) return@forEach
                    if (old.length < word.length && word.startsWith(old, ignoreCase = true)) {
                        return@forEach
                    }
                    add(old)
                }
            }.take(LIMIT)
        }
    }

    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var history: List<String> by mutableStateOf(load())
        private set

    private fun load(): List<String> = sp.getString(KEY_HISTORY, null)
        ?.split(SEP)
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.distinctBy { it.lowercase(Locale.ROOT) }
        ?.take(LIMIT)
        .orEmpty()

    private fun save() {
        sp.edit().putString(KEY_HISTORY, history.joinToString(SEP)).apply()
    }

    /**
     * 记一次查询。打字时防抖会把中间词也搜一遍，所以顺手把「新词的前缀」
     * 从历史里去掉：「沙」→「沙丘」只留后者。
     */
    fun remember(raw: String) {
        val next = merge(history, raw)
        if (next == history) return
        history = next
        save()
    }

    fun clear() {
        if (history.isEmpty()) return
        history = emptyList()
        save()
    }
}
