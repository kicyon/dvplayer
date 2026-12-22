package com.dvplayer.data

import com.dvplayer.core.ItemSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** 自动挑选播放版本的方式。 */
enum class VersionMode { Auto, PreferSource, Ask }

/** 为什么选中这一版：只用于日志和提示，不参与播放。 */
enum class VersionReason { Explicit, Resume, Remembered, Progress, Current, Preferred, Automatic }

/** 解析结果；[ask] 为 true 时调用方先让用户选版本，不自动起播。 */
data class VersionPick(val row: ItemSource, val reason: VersionReason, val ask: Boolean)

/**
 * 多版本选择偏好：`filesDir/version-prefs.json`（设备本地，不进同步）。
 *
 * 只记用户明确选过的版本、按来源偏好的模式和是否优先询问；写入走临时文件 +
 * 原子替换，崩溃不留半份 JSON。记忆条目只留最近 80 个。
 */
class VersionPrefsStore(private val file: File) {

    @Serializable
    private data class Entry(
        val itemId: String = "",
        val sourceId: String = "",
        val label: String? = null,
        val at: Long = 0,
    )

    @Serializable
    private data class Store(
        val mode: String = "auto",
        val preferredSourceId: String? = null,
        val remembered: Map<String, Entry> = emptyMap(),
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val lock = Any()
    private var store: Store? = null

    private fun load(): Store {
        synchronized(lock) {
            store?.let { return it }
            store = runCatching {
                if (!file.isFile) return@runCatching Store()
                json.decodeFromString(Store.serializer(), file.readText())
            }.getOrNull() ?: Store()
            return store!!
        }
    }

    private fun update(next: Store) {
        synchronized(lock) {
            store = next
            runCatching {
                file.parentFile?.mkdirs()
                val temp = File(file.parentFile, "${file.name}.tmp")
                temp.writeText(json.encodeToString(Store.serializer(), next))
                if (!temp.renameTo(file)) {
                    file.delete()
                    temp.renameTo(file)
                }
            }
        }
    }

    var mode: VersionMode
        get() = when (load().mode) {
            "source" -> VersionMode.PreferSource
            "ask" -> VersionMode.Ask
            else -> VersionMode.Auto
        }
        set(value) {
            val raw = when (value) {
                VersionMode.PreferSource -> "source"
                VersionMode.Ask -> "ask"
                VersionMode.Auto -> "auto"
            }
            update(load().copy(mode = raw))
        }

    var preferredSourceId: String?
        get() = load().preferredSourceId
        set(value) {
            update(load().copy(preferredSourceId = value?.trim()?.takeIf { it.isNotEmpty() }))
        }

    /** 同一作品的版本作用域：剧集按季 + 集分开记，电影按作品记。 */
    fun scope(
        kind: String?,
        tmdbId: String?,
        imdbId: String?,
        title: String?,
        year: Int?,
        season: Int? = null,
        episode: Int? = null,
    ): String {
        val key = when {
            !tmdbId.isNullOrBlank() -> "tmdb:${tmdbId.trim()}"
            !imdbId.isNullOrBlank() -> "imdb:${imdbId.trim()}"
            else -> "title:${title.orEmpty().trim().lowercase()}:${year ?: 0}"
        }
        val k = kind.orEmpty().lowercase()
        return if (k in setOf("series", "season", "episode", "tv")) {
            "episode:$key:${season ?: 0}:${episode ?: 0}"
        } else {
            "movie:$key"
        }
    }

    /** 用户明确选了某一版：记住，下次同一作品 / 同一集默认用它。 */
    fun remember(scope: String, row: ItemSource) {
        if (scope.isBlank() || row.itemId.isBlank()) return
        val current = load()
        val map = current.remembered.toMutableMap()
        map[scope] = Entry(
            itemId = row.itemId,
            sourceId = row.sourceId,
            label = row.label,
            at = System.currentTimeMillis() / 1000,
        )
        if (map.size > KEEP_ENTRIES) {
            val kept = map.entries
                .sortedByDescending { it.value.at }
                .take(KEEP_ENTRIES)
                .associate { it.key to it.value }
            map.clear()
            map.putAll(kept)
        }
        update(current.copy(remembered = map))
    }

    /** 记住的那一版：优先按条目 id；条目重建后按来源 + 标签认。 */
    fun recall(scope: String, rows: List<ItemSource>): ItemSource? {
        if (scope.isBlank()) return null
        val entry = load().remembered[scope] ?: return null
        return rows.firstOrNull { it.itemId == entry.itemId }
            ?: rows.firstOrNull {
                it.sourceId == entry.sourceId &&
                    !entry.label.isNullOrBlank() &&
                    it.label == entry.label
            }
    }

    /**
     * 默认播放版本，优先级：
     * 明确选择 > 原记录那一份（resumeItemId）> 记住的版本 > 有进度的精确资源 >
     * 当前条目 > 偏好来源 > 第一个可用。
     *
     * `ask`：模式为每次询问、没有明确选择且没有可接续的 resume 版本、可用版本 > 1。
     */
    fun resolve(
        rows: List<ItemSource>,
        scope: String,
        currentItemId: String?,
        resumeItemId: String?,
        explicitPick: ItemSource? = null,
    ): VersionPick {
        require(rows.isNotEmpty()) { "rows empty" }
        val available = rows.filter { it.available }
        if (available.isEmpty()) {
            return VersionPick(rows.first(), VersionReason.Automatic, ask = false)
        }
        fun find(id: String?): ItemSource? =
            if (id.isNullOrBlank()) null else available.firstOrNull { it.itemId == id }

        var reason = VersionReason.Explicit
        var row: ItemSource? = explicitPick?.takeIf { it.available }
        var hadResume = false
        if (row == null && find(resumeItemId) != null) {
            row = find(resumeItemId)
            reason = VersionReason.Resume
            hadResume = true
        }
        if (row == null) {
            recall(scope, available)?.let {
                row = it
                reason = VersionReason.Remembered
            }
        }
        if (row == null) {
            available.firstOrNull { it.progress > 0.01 }?.let {
                row = it
                reason = VersionReason.Progress
            }
        }
        if (row == null) {
            find(currentItemId)?.let {
                row = it
                reason = VersionReason.Current
            }
        }
        if (row == null && mode == VersionMode.PreferSource && !preferredSourceId.isNullOrBlank()) {
            available.firstOrNull { it.sourceId == preferredSourceId }?.let {
                row = it
                reason = VersionReason.Preferred
            }
        }
        if (row == null) {
            row = available.first()
            reason = VersionReason.Automatic
        }
        val ask = mode == VersionMode.Ask &&
            explicitPick == null &&
            !hadResume &&
            available.size > 1
        return VersionPick(row, reason, ask)
    }

    companion object {
        const val KEEP_ENTRIES = 80
    }
}

/**
 * 本次运行发现过的版本快照（内存）：断网 / 源暂时不可用时补出不可用行，
 * 让详情页仍能看到其它来源的版本；不可用行不能播，也不会去预取云盘直链。
 */
class VersionCache {
    private data class Key(val source: String, val tmdb: String?, val imdb: String?, val year: String?)

    private data class Cached(val at: Long, val rows: List<ItemSource>)

    private val recent = mutableMapOf<Key, Cached>()
    private val configured = mutableSetOf<String>()
    private val lock = Any()

    fun bind(sourceIds: Set<String>) {
        synchronized(lock) {
            configured.clear()
            configured.addAll(sourceIds)
            val live = sourceIds
            recent.keys.removeAll { it.source !in live }
        }
    }

    /**
     * 把离线 / 未连接源的已知版本行补进 [rows]（`available=false`）。
     * 在线源会刷新缓存；连接失败且 30 分钟内发现过的源才补旧行，其它情况不猜。
     */
    fun includeOffline(
        rows: MutableList<ItemSource>,
        tmdbId: String?,
        imdbId: String?,
        year: String?,
        connections: Map<String, com.dvplayer.core.SourceConnection>,
        configs: Collection<com.dvplayer.core.SourceConfig>,
    ) {
        if (tmdbId.isNullOrBlank() && imdbId.isNullOrBlank()) return
        val now = System.currentTimeMillis()
        val serverKinds = setOf("plex", "emby", "jellyfin", "fnos", "feiniu", "p115", "quark", "custom")
        synchronized(lock) {
            configured.clear()
            configured.addAll(configs.filter { it.kind in serverKinds }.map { it.id })
            for (connection in connections.values) {
                if (connection.id !in configured) continue
                val key = Key(connection.id, tmdbId, imdbId, year)
                if (connection.ok) {
                    val found = rows.filter { it.sourceId == connection.id && it.available }.take(32)
                    if (found.isEmpty()) {
                        recent.remove(key)
                    } else {
                        if (recent.size >= 128) {
                            recent.entries.minByOrNull { it.value.at }?.let { recent.remove(it.key) }
                        }
                        recent[key] = Cached(now, found)
                    }
                } else if (!connection.ok && isOfflineError(connection.error) &&
                    recent[key]?.let { now - it.at < 30 * 60 * 1000 } == true
                ) {
                    val cached = recent.getValue(key)
                    for (old in cached.rows) {
                        if (rows.none { it.itemId == old.itemId }) {
                            rows.add(
                                old.copy(
                                    available = false,
                                    label = "离线，请重新连接",
                                    progress = 0.0,
                                ),
                            )
                        }
                    }
                } else {
                    recent.remove(key)
                }
            }
            // 配置里存在但本次连接表没有记录（inactive）的源也按离线补旧行。
            for (sourceId in configured) {
                if (connections.containsKey(sourceId)) continue
                val matching = recent.filterKeys { it.source == sourceId }
                for ((_, cached) in matching) {
                    if (now - cached.at >= 30 * 60 * 1000) continue
                    for (old in cached.rows) {
                        if (rows.none { it.itemId == old.itemId }) {
                            rows.add(
                                old.copy(available = false, label = "离线，请重新连接", progress = 0.0),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun isOfflineError(raw: String?): Boolean {
        val text = raw.orEmpty()
        if (text.isBlank()) return true
        return listOf("timeout", "超时", "连接被拒绝", "refused", "网络不可用", "offline", "unavailable")
            .any { text.contains(it, ignoreCase = true) }
    }
}
