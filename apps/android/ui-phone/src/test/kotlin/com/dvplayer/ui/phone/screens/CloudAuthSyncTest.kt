package com.dvplayer.ui.phone.screens

import com.dvplayer.core.SourceConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** cloudAuth 节的导出 / 解析 / 应用纯逻辑（与桌面端 v2 同步契约一致）。 */
class CloudAuthSyncTest {

    private val json = Json { encodeDefaults = true; explicitNulls = false }

    private fun config(
        id: String,
        kind: String,
        name: String,
        credential: String = "",
        dataDir: String = "",
        proxy: String = "",
    ) = SourceConfig(
        id = id,
        name = name,
        kind = kind,
        base = "",
        dataDir = dataDir,
        proxy = proxy,
        credential = credential,
    )

    private fun sourceNode(source: SourceConfig, credential: String? = null): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(source.id))
        put("name", JsonPrimitive(source.name))
        put("kind", JsonPrimitive(source.kind))
        put("base", JsonPrimitive(source.base))
        if (credential != null) put("credential", JsonPrimitive(credential))
    }

    @Test
    fun `cloudAuth exports only cloud sources and omits empty credential`() {
        val section = cloudAuthSection(
            listOf(
                config("p1", "p115", "115 主号", credential = "cookie-secret", dataDir = "/local/data", proxy = "http://127.0.0.1:7890"),
                config("q1", "quark", "夸克", credential = ""),
                config("s1", "plex", "Plex 服务器", credential = "token"),
                config("l1", "local", "本地目录"),
                config("c1", "custom", "自定义源", dataDir = "/local/data"),
            ),
        )
        assertEquals("map", section["kind"]?.jsonPrimitive?.content)
        val items = section["items"]!!.jsonArray
        assertEquals(2, items.size)
        val p115 = items[0].jsonObject
        assertEquals("p1", p115["id"]?.jsonPrimitive?.content)
        val p115Data = p115["data"]!!.jsonObject
        assertEquals("cookie-secret", p115Data["credential"]?.jsonPrimitive?.content)
        assertFalse(p115Data.containsKey("dataDir"))
        assertFalse(p115Data.containsKey("proxy"))
        val quarkData = items[1].jsonObject["data"]!!.jsonObject
        assertFalse(quarkData.containsKey("credential"))
    }

    @Test
    fun `resolve keeps local path fields and falls back to local credential when remote omits it`() {
        val local = listOf(
            config("p1", "p115", "115 本地名", credential = "old-p1", dataDir = "/local/p1", proxy = "http://proxy"),
            config("q1", "quark", "夸克本地", credential = "old-q1", dataDir = "/local/q1"),
            config("gone", "p115", "将删除", credential = "old-gone"),
            config("stale", "quark", "远端没有", credential = "old-stale"),
            config("server", "plex", "Plex"),
        )
        val section = buildJsonObject {
            put("kind", JsonPrimitive("map"))
            put(
                "items",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("id", JsonPrimitive("p1"))
                            put("data", sourceNode(local[0], credential = "new-p1"))
                        },
                        buildJsonObject {
                            put("id", JsonPrimitive("q1"))
                            put("data", sourceNode(local[1], credential = null))
                        },
                        buildJsonObject {
                            put("id", JsonPrimitive("gone"))
                            put("deleted", JsonPrimitive(true))
                        },
                    ),
                ),
            )
        }
        val update = resolveCloudAuth(local, section) { id ->
            if (id == "q1") "fallback-q1" else null
        }
        assertNotNull(update)
        val p1 = update!!.keptCloud.first { it.id == "p1" }
        assertEquals("new-p1", p1.credential)
        assertEquals("/local/p1", p1.dataDir)
        assertEquals("http://proxy", p1.proxy)
        val q1 = update.keptCloud.first { it.id == "q1" }
        assertEquals("old-q1", q1.credential)
        assertEquals("/local/q1", q1.dataDir)
        assertEquals(setOf("gone", "stale"), update.removedIds.toSet())
        assertFalse(update.keptCloud.any { it.id == "server" })
        assertFalse(update.keptCloud.any { it.id == "gone" || it.id == "stale" })
    }

    @Test
    fun `resolve uses secure credential only when local config has none`() {
        val local = listOf(config("q1", "quark", "夸克", credential = "", dataDir = "/q1"))
        val section = buildJsonObject {
            put("kind", JsonPrimitive("map"))
            put(
                "items",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("id", JsonPrimitive("q1"))
                            put("data", sourceNode(local[0], credential = null))
                        },
                    ),
                ),
            )
        }
        val update = resolveCloudAuth(local, section) { "store-q1" }!!
        assertEquals("store-q1", update.keptCloud.single().credential)
        assertTrue(update.removedIds.isEmpty())
    }

    @Test
    fun `missing cloudAuth items keeps local cloud sources untouched`() {
        val local = listOf(config("p1", "p115", "115", credential = "c"))
        assertNull(resolveCloudAuth(local, buildJsonObject { put("kind", JsonPrimitive("map")) }) { null })
    }

    @Test
    fun `roundtrip export then resolve keeps cloud source identity and credential`() {
        val original = config("p1", "p115", "115 主号", credential = "cookie-1", dataDir = "/data", proxy = "http://p")
        val exported = cloudAuthSection(listOf(original))
        val update = resolveCloudAuth(listOf(original), exported) { null }!!
        assertEquals(1, update.keptCloud.size)
        val restored = update.keptCloud.single()
        assertEquals(original.id, restored.id)
        assertEquals(original.kind, restored.kind)
        assertEquals(original.name, restored.name)
        assertEquals("cookie-1", restored.credential)
        assertEquals("/data", restored.dataDir)
        assertEquals("http://p", restored.proxy)
        assertTrue(update.removedIds.isEmpty())
    }
}
