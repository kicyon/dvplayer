package com.dvplayer.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.LiveProgramme
import com.dvplayer.core.MediaItem
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** 每个直播库独立保存频道与节目单；切库时由页面取消旧请求。 */
class SourceLiveGuide(private val repo: DvRepository, private val libraryId: String) {
    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var groups by mutableStateOf<List<LiveChannelGroup>>(emptyList())
        private set
    var group by mutableStateOf<LiveChannelGroup?>(null)
        private set
    var query by mutableStateOf("")
        private set
    var channels by mutableStateOf<List<MediaItem>>(emptyList())
        private set
    var channel by mutableStateOf<MediaItem?>(null)
        private set

    /** 频道当前节目副标题缓存（频道 id → 原始标题，供列表副标题和搜索已加载节目共用）。 */
    var subtitles by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    private var groupChannels: List<MediaItem> = emptyList()

    suspend fun load() {
        runCatchingNoCancellation {
            val all = mutableListOf<MediaItem>()
            for (page in 1..10) {
                val result = repo.items(libraryId, page = page, pageSize = 200)
                all += result.items
                if (!result.more || result.items.isEmpty()) break
            }
            groupLiveChannels(all.distinctBy { it.id })
        }.onSuccess {
            groups = it
            it.firstOrNull()?.let { first -> filter(first, "") }
        }.onFailure { error = friendlyError(it.message) }
        loading = false
    }

    fun filter(next: LiveChannelGroup, search: String = "") {
        val groupChanged = group?.title != next.title
        group = next
        query = search
        if (groupChanged) groupChannels = next.channels
        applyFilter(keepSelection = !groupChanged)
    }

    private fun applyFilter(keepSelection: Boolean) {
        val term = query.trim()
        channels = if (term.isEmpty()) groupChannels else groupChannels.filter { matches(it, term) }
        val previous = channel
        val next = (if (keepSelection) channels.firstOrNull { it.id == previous?.id } else null)
            ?: channels.firstOrNull()
        select(next)
    }

    private fun matches(item: MediaItem, term: String): Boolean {
        fun hit(raw: String?): Boolean {
            val value = raw.orEmpty()
            return value.contains(term, ignoreCase = true) ||
                liveDisplayTitle(value).contains(term, ignoreCase = true)
        }
        return hit(item.title) || hit(subtitles[item.id])
    }

    fun subtitleFor(id: String): String? = subtitles[id]

    private fun cacheSubtitle(id: String, title: String) {
        if (subtitles[id] == title) return
        subtitles = subtitles + (id to title)
        if (group != null && query.isNotBlank()) applyFilter(keepSelection = true)
    }

    /** 有限并发预取频道当前节目副标题；切换分组/离开页面时随调用协程取消。 */
    suspend fun prefetchChannelMeta(channels: List<MediaItem>, limit: Int = 18, concurrency: Int = 3) {
        val selectedId = channel?.id
        val targets = channels.take(limit).filter { item ->
            item.id != selectedId && !subtitles.containsKey(item.id)
        }
        if (targets.isEmpty()) return
        val slots = Semaphore(concurrency)
        coroutineScope {
            targets.forEach { item ->
                launch {
                    slots.withPermit {
                        val result = runCatchingNoCancellation { repo.liveProgrammes(item.id, false) }
                        result.onSuccess { list ->
                            cacheSubtitle(item.id, liveCurrentTitle(list).orEmpty())
                        }
                    }
                }
            }
        }
    }

    private val cache = mutableMapOf<String, List<LiveProgramme>>()
    var programmes by mutableStateOf<List<LiveProgramme>>(emptyList())
        private set
    var programmeError by mutableStateOf<String?>(null)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var programmeLoading by mutableStateOf(false)
        private set

    fun select(next: MediaItem?) {
        if (channel?.id == next?.id) return
        channel = next
        val cached = cache[next?.id]
        programmes = cached.orEmpty()
        programmeLoading = next != null && cached == null
        refreshing = false
        programmeError = null
    }

    fun refresh() {
        if (channel == null || programmeLoading) return
        programmeLoading = true
        programmeError = null
        refreshing = true
    }

    /** 在以频道和刷新状态为键的 LaunchedEffect 中调用。 */
    suspend fun loadProgrammes() {
        val id = channel?.id ?: return
        if (!programmeLoading) return
        val result = runCatchingNoCancellation { repo.liveProgrammes(id, refreshing) }
        if (channel?.id != id) return
        result.onSuccess {
            programmes = it.sortedBy { entry -> entry.startMs }
            cache[id] = programmes
            liveCurrentTitle(programmes)?.let { title -> cacheSubtitle(id, title) }
        }.onFailure {
            // 失败不再保留旧节目单：与 Windows 一致只显示「当前暂无节目」，接下来区域隐藏。
            programmes = emptyList()
            cache.remove(id)
            cacheSubtitle(id, "")
            val raw = it.message.orEmpty()
            programmeError = if (raw.contains("UNSUPPORTED") || raw.contains("不支持")) {
                "暂无节目单"
            } else {
                "节目单加载失败：${friendlyError(raw)}"
            }
        }
        programmeLoading = false
        refreshing = false
    }
}
