package com.dvplayer.data

import com.dvplayer.core.CatalogHome

/** 搜索范围选择器里的一个库条目；网盘库的 libraryId 为 `catalog:<编号>`。 */
data class ScopeLibraryItem(
    val sourceId: String,
    val sourceName: String,
    val libraryId: String,
    val title: String,
    val cloud: Boolean,
)

/** 把服务端库与网盘媒体库合并成范围选择器的扁平列表（不重复、按源过滤）。 */
fun buildScopeLibraries(
    repo: DvRepository,
    cloudHome: CatalogHome?,
    sourceIds: Set<String>,
    sourceNames: Map<String, String>,
): List<ScopeLibraryItem> {
    val server = repo.libraries
        .filter { it.category != "cloud" && it.category != "hidden" && it.sourceId in sourceIds }
        .map { lib ->
            ScopeLibraryItem(
                sourceId = lib.sourceId,
                sourceName = sourceNames[lib.sourceId] ?: "媒体源",
                libraryId = lib.id,
                title = lib.title,
                cloud = false,
            )
        }
    val cloud = cloudHome?.libraries.orEmpty().flatMap { lib ->
        lib.roots.map { it.source }.distinct().mapNotNull { owner ->
            if (owner !in sourceIds) {
                null
            } else {
                ScopeLibraryItem(
                    sourceId = owner,
                    sourceName = sourceNames[owner] ?: "媒体源",
                    libraryId = "catalog:${lib.id}",
                    title = lib.name,
                    cloud = true,
                )
            }
        }
    }
    return (server + cloud).distinctBy { it.sourceId to it.libraryId }
}
