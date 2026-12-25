package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 媒体库的两种版式。 */
enum class LibraryView(val id: String) {
    Grid("grid"),
    List("list"),
    ;

    companion object {
        fun byId(id: String?): LibraryView =
            entries.firstOrNull { it.id == id?.trim() } ?: Grid
    }
}

/** 源卡片的排序。 */
enum class LibrarySort(val id: String, val label: String) {
    /** 已连接优先 → 最近打开 → 名称。 */
    Recent("recent", "最近打开"),
    Name("name", "名称"),
    /** 手动拖拽排序；顺序存在源配置里。 */
    Custom("custom", "自定义"),
    ;

    companion object {
        fun byId(id: String?): LibrarySort =
            entries.firstOrNull { it.id == id?.trim() } ?: Recent
    }
}

/**
 * 媒体库页面的偏好：版式、排序、每个源上次打开的时间。
 *
 * 单独一份 SharedPreferences（`dv_library`），不碰共享核心里那份源配置
 * （`SourceStore` 桌面端也在用，不该塞 UI 偏好）。
 *
 * 上次打开只用于「最近打开」排序，不在卡片上展示——卡片上那行相对时间是
 * 「最后播放」（[LastPlayedStore] / records），两个字段语义不要混；
 * [opened] 是 Compose 状态，写完卡片立刻重排。
 */
class LibraryPrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var view: LibraryView by mutableStateOf(LibraryView.byId(prefs.getString(KEY_VIEW, null)))
        private set

    var sort: LibrarySort by mutableStateOf(LibrarySort.byId(prefs.getString(KEY_SORT, null)))
        private set

    /** sourceId → 上次打开的时间（epoch ms）。 */
    private val opened = mutableStateMapOf<String, Long>().apply {
        prefs.all.forEach { (key, value) ->
            if (key.startsWith(KEY_OPENED) && value is Long) {
                put(key.removePrefix(KEY_OPENED), value)
            }
        }
    }

    /** 打开记录变了就 +1，卡片排序的 `remember` 拿它当 key。 */
    var openedRevision by mutableIntStateOf(0)
        private set

    fun chooseView(value: LibraryView) {
        if (value == view) return
        view = value
        prefs.edit().putString(KEY_VIEW, value.id).apply()
    }

    fun toggleView() = chooseView(if (view == LibraryView.Grid) LibraryView.List else LibraryView.Grid)

    fun chooseSort(value: LibrarySort) {
        if (value == sort) return
        sort = value
        prefs.edit().putString(KEY_SORT, value.id).apply()
    }

    /** 没打开过就是 0。 */
    fun lastOpened(sourceId: String): Long = opened[sourceId] ?: 0L

    fun markOpened(sourceId: String) {
        val now = System.currentTimeMillis()
        opened[sourceId] = now
        openedRevision += 1
        prefs.edit().putLong(KEY_OPENED + sourceId, now).apply()
    }

    fun forget(sourceId: String) {
        if (opened.remove(sourceId) != null) openedRevision += 1
        prefs.edit().remove(KEY_OPENED + sourceId).apply()
    }

    private companion object {
        const val FILE = "dv_library"
        const val KEY_VIEW = "view"
        const val KEY_SORT = "sort"
        const val KEY_OPENED = "last_opened."
    }
}
