package com.dvplayer.ui.phone.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.SubtitleStyle
import com.dvplayer.core.SubtitleStyleCodec

/**
 * 字幕外观的本地存储。键名和 [SubtitleStyle] 字段一一对应；
 * 读的时候走 [SubtitleStyleCodec]，坏值只回退自己，不会让整份样式读不出来。
 */
class SubtitleStylePrefs(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var style by mutableStateOf(load())
        private set

    fun update(value: SubtitleStyle) {
        val normalized = value.normalized()
        style = normalized
        save(normalized)
    }

    fun reset() {
        update(SubtitleStyle())
    }

    private fun load(): SubtitleStyle {
        val values = runCatching { sp.all }.getOrDefault(emptyMap())
        return SubtitleStyleCodec.decode(values)
    }

    private fun save(style: SubtitleStyle) {
        val editor = sp.edit()
        SubtitleStyleCodec.encode(style).forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is String -> editor.putString(key, value)
                is Number -> editor.putString(key, value.toString())
                else -> Unit
            }
        }
        editor.apply()
    }

    private companion object {
        const val FILE = "dv_subtitle_style"
    }
}
