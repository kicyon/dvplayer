package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** 搜索 / 浏览范围的取值：全部、单个源、单个库、自定义聚合。 */
object SearchScopeKinds {
    const val All = "all"
    const val Source = "source"
    const val Library = "library"
    const val Aggregate = "aggregate"
}

/** 当前选中的搜索范围，跟着设置落盘；库范围同时记源与库引用。 */
@Serializable
data class SearchScopeSelection(
    val kind: String = SearchScopeKinds.All,
    val sourceId: String? = null,
    /** 库引用：服务端完整库 id，或网盘的 `catalog:<编号>`。 */
    val libraryId: String? = null,
    val aggregateId: String? = null,
    val title: String? = null,
)

/** 聚合范围成员：整个源（libraryId 为空）或某个库。 */
@Serializable
data class SearchScopeMember(
    val sourceId: String,
    val libraryId: String? = null,
    val title: String = "",
)

/** 自定义聚合范围：只引用本机已有的源 / 库，不复制数据。 */
@Serializable
data class SearchAggregate(
    val id: String,
    val name: String,
    val members: List<SearchScopeMember> = emptyList(),
)

/** 一次查询实际传给核心的范围；sources 与 libraries 是并集语义。 */
data class SearchScopePlan(
    val sources: List<String> = emptyList(),
    val libraries: List<String> = emptyList(),
    val title: String = "所有媒体库",
    val crossSource: Boolean = true,
    val empty: Boolean = false,
)

/** 与桌面端 SearchScopes 相同的解析口径；纯函数，便于单测。 */
object SearchScopes {
    fun find(aggregates: List<SearchAggregate>, id: String?): SearchAggregate? =
        if (id.isNullOrEmpty()) null else aggregates.firstOrNull { it.id == id }

    fun newAggregateId(list: List<SearchAggregate>): String {
        var i = 1
        while (true) {
            val id = "agg$i"
            if (list.none { it.id == id }) return id
            i++
        }
    }

    fun resolve(
        selection: SearchScopeSelection,
        aggregates: List<SearchAggregate>,
        configuredSourceIds: Set<String>,
        sourceNames: Map<String, String>,
        disableCrossSource: Boolean,
        lastSourceId: String?,
    ): SearchScopePlan {
        fun sourceName(id: String?): String =
            sourceNames[id]?.takeIf { it.isNotBlank() } ?: "媒体源"

        when (selection.kind) {
            SearchScopeKinds.Source -> {
                val sid = selection.sourceId
                if (!sid.isNullOrEmpty() && sid in configuredSourceIds) {
                    return SearchScopePlan(
                        sources = listOf(sid),
                        title = sourceName(sid),
                        crossSource = false,
                    )
                }
            }
            SearchScopeKinds.Library -> {
                val lid = selection.libraryId
                val owner = selection.sourceId
                if (!lid.isNullOrEmpty() && !owner.isNullOrEmpty() && owner in configuredSourceIds) {
                    return SearchScopePlan(
                        libraries = listOf(lid),
                        title = selection.title?.takeIf { it.isNotBlank() } ?: lid,
                        crossSource = false,
                    )
                }
            }
            SearchScopeKinds.Aggregate -> if (!disableCrossSource) {
                val aggregate = find(aggregates, selection.aggregateId)
                if (aggregate != null) {
                    val sources = aggregate.members
                        .filter { it.libraryId.isNullOrEmpty() && it.sourceId in configuredSourceIds }
                        .map { it.sourceId }
                        .distinct()
                    val libraries = aggregate.members
                        .filter { !it.libraryId.isNullOrEmpty() && it.sourceId in configuredSourceIds }
                        .map { it.libraryId!! }
                        .distinct()
                    if (sources.isEmpty() && libraries.isEmpty()) {
                        return SearchScopePlan(
                            title = aggregate.name,
                            crossSource = false,
                            empty = true,
                        )
                    }
                    return SearchScopePlan(
                        sources = sources,
                        libraries = libraries,
                        title = aggregate.name,
                        crossSource = true,
                    )
                }
            }
        }

        if (disableCrossSource) {
            val single = lastSourceId?.takeIf { it.isNotEmpty() && it in configuredSourceIds }
                ?: configuredSourceIds.firstOrNull()
            return if (single == null) {
                SearchScopePlan(title = "全部媒体库", crossSource = false, empty = true)
            } else {
                SearchScopePlan(
                    sources = listOf(single),
                    title = sourceName(single),
                    crossSource = false,
                )
            }
        }
        return SearchScopePlan(title = "所有媒体库", crossSource = true)
    }

    fun normalize(aggregates: List<SearchAggregate>): List<SearchAggregate> = aggregates
        .filter { it.id.isNotBlank() }
        .map { aggregate ->
            aggregate.copy(
                name = aggregate.name.trim().ifEmpty { "未命名聚合" },
                members = aggregate.members
                    .filter { it.sourceId.isNotBlank() }
                    .distinctBy { it.sourceId to it.libraryId },
            )
        }

    fun normalizeSelection(selection: SearchScopeSelection): SearchScopeSelection {
        val kind = selection.kind.takeIf {
            it in setOf(SearchScopeKinds.All, SearchScopeKinds.Source,
                SearchScopeKinds.Library, SearchScopeKinds.Aggregate)
        } ?: SearchScopeKinds.All
        return selection.copy(kind = kind)
    }
}

/** 搜索范围 / 聚合 / 关闭跨源的本机持久化。 */
class SearchScopePrefs(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    var selection by mutableStateOf(loadSelection())
        private set
    var aggregates by mutableStateOf(loadAggregates())
        private set
    var disableCrossSource by mutableStateOf(sp.getBoolean(KEY_DISABLE_CROSS, false))
        private set

    private fun loadSelection(): SearchScopeSelection {
        val raw = sp.getString(KEY_SCOPE, null) ?: return SearchScopeSelection()
        return runCatching { json.decodeFromString(SearchScopeSelection.serializer(), raw) }
            .getOrNull()?.let(SearchScopes::normalizeSelection) ?: SearchScopeSelection()
    }

    private fun loadAggregates(): List<SearchAggregate> {
        val raw = sp.getString(KEY_AGGREGATES, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(SearchAggregate.serializer()), raw)
        }.getOrNull()?.let(SearchScopes::normalize) ?: emptyList()
    }

    fun select(next: SearchScopeSelection) {
        val normalized = SearchScopes.normalizeSelection(next)
        selection = normalized
        sp.edit().putString(KEY_SCOPE, json.encodeToString(SearchScopeSelection.serializer(), normalized)).apply()
    }

    fun clearSelection() = select(SearchScopeSelection())

    fun saveAggregates(next: List<SearchAggregate>) {
        val normalized = SearchScopes.normalize(next)
        aggregates = normalized
        sp.edit().putString(KEY_AGGREGATES, json.encodeToString(ListSerializer(SearchAggregate.serializer()), normalized))
            .apply()
    }

    fun upsertAggregate(aggregate: SearchAggregate) {
        val list = aggregates.toMutableList()
        val index = list.indexOfFirst { it.id == aggregate.id }
        if (index >= 0) list[index] = aggregate else list.add(aggregate)
        saveAggregates(list)
    }

    fun removeAggregate(id: String) {
        saveAggregates(aggregates.filterNot { it.id == id })
        if (selection.kind == SearchScopeKinds.Aggregate && selection.aggregateId == id) {
            clearSelection()
        }
    }

    fun moveAggregate(id: String, delta: Int) {
        val list = aggregates.toMutableList()
        val index = list.indexOfFirst { it.id == id }
        val target = index + delta
        if (index < 0 || target < 0 || target >= list.size) return
        val item = list.removeAt(index)
        list.add(target, item)
        saveAggregates(list)
    }

    fun chooseDisableCrossSource(value: Boolean) {
        disableCrossSource = value
        sp.edit().putBoolean(KEY_DISABLE_CROSS, value).apply()
    }

    fun resolve(
        sourceIds: Set<String>,
        sourceNames: Map<String, String>,
        lastSourceId: String?,
    ): SearchScopePlan =
        SearchScopes.resolve(selection, aggregates, sourceIds, sourceNames, disableCrossSource, lastSourceId)

    private companion object {
        const val FILE = "dv_search_scope"
        const val KEY_SCOPE = "scope"
        const val KEY_AGGREGATES = "aggregates"
        const val KEY_DISABLE_CROSS = "disable_cross_source"
    }
}

/** 供 UI 展示的聚合序列化辅助。 */
fun SearchAggregate.toJson(): JsonObject =
    Json.encodeToJsonElement(SearchAggregate.serializer(), this) as JsonObject
