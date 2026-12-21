package com.dvplayer.data

import com.dvplayer.core.ItemSource
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 网盘目录 / 搜索范围 / 刮削偏好 / 版本偏好的纯逻辑回归。 */
class CloudLogicTest {

    // ---------------------------------------------------------------- 搜索范围

    private val sources = setOf("s1", "s2")
    private val names = mapOf("s1" to "主源", "s2" to "备用源")

    @Test
    fun `scope resolves all source library and aggregate selections`() {
        val all = SearchScopes.resolve(
            SearchScopeSelection(),
            emptyList(),
            sources,
            names,
            disableCrossSource = false,
            lastSourceId = "s1",
        )
        assertTrue(all.crossSource)
        assertTrue(all.sources.isEmpty() && all.libraries.isEmpty())

        val single = SearchScopes.resolve(
            SearchScopeSelection(kind = SearchScopeKinds.Source, sourceId = "s2"),
            emptyList(),
            sources,
            names,
            disableCrossSource = false,
            lastSourceId = "s1",
        )
        assertEquals(listOf("s2"), single.sources)
        assertEquals("备用源", single.title)
        assertFalse(single.crossSource)

        val library = SearchScopes.resolve(
            SearchScopeSelection(
                kind = SearchScopeKinds.Library,
                sourceId = "s1",
                libraryId = "catalog:7",
                title = "电影库",
            ),
            emptyList(),
            sources,
            names,
            disableCrossSource = false,
            lastSourceId = null,
        )
        assertEquals(listOf("catalog:7"), library.libraries)
        assertEquals("电影库", library.title)
        assertTrue(library.sources.isEmpty())
    }

    @Test
    fun `aggregate unions source and library members and skips unavailable sources`() {
        val aggregate = SearchAggregate(
            id = "agg1",
            name = "常用",
            members = listOf(
                SearchScopeMember("s1", null, "主源"),
                SearchScopeMember("s2", "lib-2", "备用剧集"),
                SearchScopeMember("old", "lib-old", "旧源"),
                SearchScopeMember("s1", "lib-1", "主源电影"),
            ),
        )
        val plan = SearchScopes.resolve(
            SearchScopeSelection(kind = SearchScopeKinds.Aggregate, aggregateId = "agg1"),
            listOf(aggregate),
            sources,
            names,
            disableCrossSource = false,
            lastSourceId = null,
        )
        assertEquals(listOf("s1"), plan.sources)
        assertEquals(setOf("lib-2", "lib-1"), plan.libraries.toSet())
        assertEquals("常用", plan.title)
        assertTrue(plan.crossSource)
    }

    @Test
    fun `disable cross source falls back to last source and aggregate is unavailable`() {
        val fallback = SearchScopes.resolve(
            SearchScopeSelection(),
            emptyList(),
            sources,
            names,
            disableCrossSource = true,
            lastSourceId = "s2",
        )
        assertEquals(listOf("s2"), fallback.sources)
        assertEquals("备用源", fallback.title)
        assertFalse(fallback.crossSource)

        val aggregate = SearchScopes.resolve(
            SearchScopeSelection(kind = SearchScopeKinds.Aggregate, aggregateId = "agg1"),
            listOf(SearchAggregate(id = "agg1", name = "聚合", members = listOf(SearchScopeMember("s1")))),
            sources,
            names,
            disableCrossSource = true,
            lastSourceId = "s1",
        )
        assertEquals(listOf("s1"), aggregate.sources)
    }

    @Test
    fun `stale selection and empty aggregate are marked empty or normalized`() {
        val staleSource = SearchScopes.resolve(
            SearchScopeSelection(kind = SearchScopeKinds.Source, sourceId = "removed"),
            emptyList(),
            sources,
            names,
            disableCrossSource = false,
            lastSourceId = null,
        )
        assertTrue(staleSource.crossSource)
        assertTrue(staleSource.sources.isEmpty())

        val emptyAggregate = SearchScopes.resolve(
            SearchScopeSelection(kind = SearchScopeKinds.Aggregate, aggregateId = "agg1"),
            listOf(SearchAggregate(id = "agg1", name = "空", members = listOf(SearchScopeMember("removed")))),
            sources,
            names,
            disableCrossSource = false,
            lastSourceId = null,
        )
        assertTrue(emptyAggregate.empty)

        val invalid = SearchScopes.normalizeSelection(SearchScopeSelection(kind = "nonsense"))
        assertEquals(SearchScopeKinds.All, invalid.kind)
        assertEquals("agg2", SearchScopes.newAggregateId(listOf(SearchAggregate(id = "agg1", name = "x"))))
    }

    // ---------------------------------------------------------------- 目录节点

    @Test
    fun `cloud node decodes folder and video item ids and classifies files`() {
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("电影.mkv".toByteArray())
        val video = CloudNodes.fromItemId("s1:f:raw123:$encoded")
        assertNotNull(video)
        assertEquals("s1", video!!.source)
        assertEquals("raw123", video.raw)
        assertEquals("电影.mkv", video.name)
        assertFalse(video.isFolder)

        val folder = CloudNodes.fromItemId("s1:d:99:${encoded}", "目录")
        assertTrue(folder!!.isFolder)
        assertEquals("电影.mkv", folder.name)

        assertEquals("folder", CloudNodes.fileCategory(com.dvplayer.core.CatalogNode("s1", "r", "d", kind = "folder")))
        assertEquals("video", CloudNodes.fileCategory(com.dvplayer.core.CatalogNode("s1", "r", "a.mkv", kind = "video")))
        assertEquals("audio", CloudNodes.fileCategory(com.dvplayer.core.CatalogNode("s1", "r", "a.flac", kind = "other")))
        assertTrue(CloudNodes.formatSize(1536).contains("B"))
        assertTrue(CloudNodes.formatSize(2L * 1024 * 1024).contains("MB"))
    }

    // ---------------------------------------------------------------- 刮削偏好

    private fun flag(json: JsonObject, key: String) =
        (json[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

    @Test
    fun `scrape prefs normalize coerces bad values and fills defaults`() {
        val normalized = ScrapePrefs.normalize(
            buildJsonObject {
                put("read", JsonPrimitive("huge"))
                put("nfo", JsonPrimitive("not-bool"))
                put("language", JsonPrimitive(""))
                put("movieSize", JsonPrimitive("w999999999999999999999999999999999999999"))
            },
        )
        assertEquals("low", ScrapePrefs.text(normalized, "read"))
        assertEquals(true, flag(normalized, "nfo"))
        assertEquals("zh-CN", ScrapePrefs.text(normalized, "language"))
        assertTrue(ScrapePrefs.text(normalized, "movieSize").length <= 32)

        val built = ScrapePrefs.build(
            autoNew = false,
            autoAdded = true,
            read = "full",
            skipLocked = false,
            nfo = true,
            localPoster = false,
            language = "en-US",
            posterLanguage = "en",
            fallback = "zh",
            last = "original",
            movieSize = "w500",
            tvSize = "w780",
            backdropSize = "w1280",
            stillSize = "w300",
        )
        assertEquals("full", ScrapePrefs.text(built, "read"))
        assertEquals(false, ScrapePrefs.flag(built, "autoNew"))
        assertEquals("en-US", ScrapePrefs.text(built, "language"))
    }

    // ---------------------------------------------------------------- 版本偏好

    private fun row(id: String, source: String, available: Boolean = true, progress: Double = 0.0) =
        ItemSource(
            itemId = id,
            sourceId = source,
            sourceName = source,
            label = id,
            available = available,
            progress = progress,
        )

    @Test
    fun `version prefs resolve explicit resume remembered preferred and ask modes`() {
        val file = File.createTempFile("version-prefs-", ".json")
        file.delete()
        try {
            val prefs = VersionPrefsStore(file)
            assertEquals("movie:tmdb:42", prefs.scope("movie", "42", null, "Dune", 2021))
            assertEquals("episode:tmdb:9:2:3", prefs.scope("episode", "9", null, "Show", 2020, 2, 3))

            val rows = listOf(
                row("a", "s1", progress = 0.5),
                row("b", "s2"),
                row("offline", "s3", available = false),
            )
            val scope = prefs.scope("movie", "42", null, "Dune", 2021)
            val progressPick = prefs.resolve(rows, scope, currentItemId = "b", resumeItemId = null)
            assertEquals("a", progressPick.row.itemId)
            val resumePick = prefs.resolve(rows, scope, currentItemId = "b", resumeItemId = "b")
            assertEquals("b", resumePick.row.itemId)
            assertEquals(VersionReason.Resume, resumePick.reason)

            prefs.mode = VersionMode.Ask
            val ask = prefs.resolve(rows, scope, currentItemId = "b", resumeItemId = "b")
            assertFalse(ask.ask)
            val askNew = prefs.resolve(rows, scope, currentItemId = null, resumeItemId = null)
            assertTrue(askNew.ask) // 每次询问且没有可接续记录：即使能挑出进度版本也先让用户确认

            val rememberRows = listOf(row("b", "s2"), row("a", "s1"))
            prefs.remember(scope, rememberRows[0])
            assertEquals("b", prefs.recall(scope, rememberRows)?.itemId)
            prefs.mode = VersionMode.Ask
            val askWithoutProgress = prefs.resolve(
                listOf(row("a", "s1"), row("b", "s2")),
                prefs.scope("movie", "99", null, "Other", 2000),
                currentItemId = "a",
                resumeItemId = null,
            )
            assertTrue(askWithoutProgress.ask)

            prefs.mode = VersionMode.PreferSource
            prefs.preferredSourceId = "s2"
            val preferred = prefs.resolve(
                listOf(row("a", "s1"), row("b", "s2")),
                prefs.scope("movie", "100", null, "Third", 2001),
                currentItemId = null,
                resumeItemId = null,
            )
            assertEquals("b", preferred.row.itemId)
            assertEquals(VersionReason.Preferred, preferred.reason)
        } finally {
            file.delete()
        }
    }
}
