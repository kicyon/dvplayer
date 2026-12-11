package com.dvplayer.ui.phone.danmaku

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.DanmakuSettings
import com.dvplayer.core.DanmakuSettingsCodec

/**
 * 弹幕设置的本地存储（设置页与播放页共用）。
 *
 * 键名和 [DanmakuSettings] 字段一一对应；读的时候走 [DanmakuSettingsCodec]，
 * 坏值只回退自己，不会让整份设置读不出来。旧版只有开关 / 区域 / 字号三个键，
 * `font_size`（脚本字号 18–54）会按 24 = 100% 迁到 `font_percent`。
 */
class DanmakuPrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var settings by mutableStateOf(load())
        private set

    fun update(value: DanmakuSettings) {
        val normalized = value.normalized()
        settings = normalized
        save(normalized)
    }

    fun update(transform: (DanmakuSettings) -> DanmakuSettings) = update(transform(settings))

    fun reset() = update(DanmakuSettings())

    /**
     * 监听其它 [DanmakuPrefs] 实例（设置页）写入的改动，返回注销函数。
     * 播放页会话持有自己的设置副本，总开关 / 换源要即时同步过去。
     */
    fun observeChanges(onChange: (DanmakuSettings) -> Unit): () -> Unit {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onChange(load())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    private fun load(): DanmakuSettings {
        val values = runCatching { prefs.all }.getOrDefault(emptyMap())
        return DanmakuSettingsCodec.decode(values)
    }

    private fun save(value: DanmakuSettings) {
        val editor = prefs.edit()
        DanmakuSettingsCodec.encode(value).forEach { (key, item) ->
            when (item) {
                is Boolean -> editor.putBoolean(key, item)
                is String -> editor.putString(key, item)
                is Number -> editor.putString(key, item.toString())
                else -> Unit
            }
        }
        editor.apply()
    }

    private companion object {
        const val FILE = "dv_danmaku"
    }
}
