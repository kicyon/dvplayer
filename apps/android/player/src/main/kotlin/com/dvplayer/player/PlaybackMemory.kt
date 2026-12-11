package com.dvplayer.player

import android.content.Context

/**
 * 续播位置（A4「进度」）。按片源地址存最后一次播放位置。
 *
 * 只存本地状态，够验证「退出再进从原位置继续」；正式的记录同步走 A3 的库数据层。
 *
 * 条目有上限（[MAX_ENTRIES]）：save 写入后超限就淘汰最旧的条目。片源 URL 带
 * 轮换 token 时每次播放都是新地址，不设上限会单调堆积。每个条目配一个
 * `ts:` 毫秒时间戳用于排序；旧数据没有时间戳，一律视为最旧、最先淘汰。
 */
class PlaybackMemory(context: Context) : ProgressStore {

    private val prefs =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    override fun position(url: String): Long = prefs.getLong(PlaybackEviction.posKey(url), 0L)

    override fun save(url: String, positionMs: Long, durationMs: Long) {
        if (durationMs <= 0) return
        // 播到片尾附近就把记录清掉，下次从头开始。
        if (positionMs >= durationMs - END_MARGIN_MS) {
            removeEntry(url)
            return
        }
        val editor = prefs.edit()
        editor.putLong(PlaybackEviction.posKey(url), positionMs)
        editor.putLong(PlaybackEviction.tsKey(url), System.currentTimeMillis())
        editor.apply()
        evictOverLimit()
    }

    fun clear(url: String) {
        removeEntry(url)
    }

    private fun removeEntry(url: String) {
        val editor = prefs.edit()
        for (key in PlaybackEviction.keysOf(url)) editor.remove(key)
        editor.apply()
    }

    /**
     * 超过条数上限就淘汰最旧的条目。条目数不会超过上限，getAll 的开销可忽略；
     * 淘汰时 pos 与 ts 两个键成对删除。
     */
    private fun evictOverLimit() {
        val all = prefs.all
        val entries = HashMap<String, Long?>()
        for (key in all.keys) {
            if (!key.startsWith(PlaybackEviction.POS_PREFIX)) continue
            val url = key.removePrefix(PlaybackEviction.POS_PREFIX)
            entries[url] = all[PlaybackEviction.tsKey(url)] as? Long
        }
        val evict = PlaybackEviction.toEvict(entries, MAX_ENTRIES)
        if (evict.isEmpty()) return
        val editor = prefs.edit()
        for (url in evict) {
            for (key in PlaybackEviction.keysOf(url)) editor.remove(key)
        }
        editor.apply()
    }

    private companion object {
        const val PREF_NAME = "dvplayer_playback"
        const val END_MARGIN_MS = 5_000L

        /** 续播条目上限；远超任何真实使用，防止 URL 带轮换 token 时无限堆积。 */
        const val MAX_ENTRIES = 500
    }
}

/**
 * 续播条目的淘汰规划（纯函数，无 Android 依赖，可单测）。
 *
 * 排序口径：无时间戳（旧数据）的条目视为最旧、最先淘汰；有时间戳的按时间戳
 * 升序；时间戳相同按 URL 字典序升序——保证淘汰顺序稳定、可复现。
 */
internal object PlaybackEviction {

    const val POS_PREFIX = "pos:"
    const val TS_PREFIX = "ts:"

    /** 无时间戳的旧数据按最旧处理（等价于时间戳取 [Long.MIN_VALUE]）。 */
    private const val NO_TS = Long.MIN_VALUE

    fun posKey(url: String): String = POS_PREFIX + url

    fun tsKey(url: String): String = TS_PREFIX + url

    /** 一个条目对应的全部键；pos 与 ts 成对写入、成对删除。 */
    fun keysOf(url: String): List<String> = listOf(posKey(url), tsKey(url))

    /**
     * 给定全部条目与其时间戳，返回该删哪些：条目数超过 [limit] 时删最旧的
     * 若干条（使总数回到上限），否则返回空表。返回顺序即淘汰顺序（最旧在前）。
     *
     * @param entries URL -> 最近一次保存的毫秒时间戳；旧数据没有时间戳为 null
     */
    fun toEvict(entries: Map<String, Long?>, limit: Int): List<String> {
        val excess = entries.size - limit
        if (excess <= 0) return emptyList()
        return entries.entries
            .sortedWith(compareBy({ it.value ?: NO_TS }, { it.key }))
            .take(excess)
            .map { it.key }
    }
}
