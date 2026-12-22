package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hero 组内随机化 [randomizeHeroOrder]（手机 / TV 首页 hero 管线共用）。
 *
 * 钉住「轮播来回总是那几个」修复的核心行为：横版图是唯一画质档（保留、横版图卡
 * 恒在前），简介 / 评分不再参与排序，组内随机——同一候选池多次取数顺序不同、
 * 画质档内头部卡轮换。
 */
class HeroRandomizeTest {

    private data class Entry(val id: String, val backdrop: String?)

    private fun entry(id: String, backdrop: String?) = Entry(id, backdrop)

    /** 走一遍 [randomizeHeroOrder] 返回 id 顺序；横版图判定口径与生产一致（空白 = 无横版图）。 */
    private fun shuffle(entries: List<Entry>): List<String> =
        randomizeHeroOrder(entries) { !it.backdrop.isNullOrBlank() }.map { it.id }

    @Test
    fun `backdrop tier stays ahead of poster tier`() {
        // 跨档顺序稳定：无论组内怎么打散，横版图卡恒在海报卡之前；空白 backdrop 算无横版图。
        val entries = listOf(
            entry("bd-1", "b1"), entry("p-1", null),
            entry("bd-2", "b2"), entry("p-2", "  "),
            entry("bd-3", "b3"), entry("p-3", null),
        )
        repeat(50) {
            val order = shuffle(entries)
            assertEquals(setOf("bd-1", "bd-2", "bd-3"), order.take(3).toSet())
            assertEquals(setOf("p-1", "p-2", "p-3"), order.takeLast(3).toSet())
        }
    }

    @Test
    fun `same pool yields different orders across runs`() {
        // 同一候选池多次 plan 顺序不同：全局随机源下多次调用不应全部一致
        // （旧的固定排序每次顺序都一样，正是「来回那几个」的根因）。
        val entries = (1..8).map { entry("i$it", "b$it") }
        val orders = (1..20).map { shuffle(entries) }
        assertTrue(
            "20 次调用应出现多种不同顺序，实际只有 ${orders.distinct().size} 种",
            orders.distinct().size > 1,
        )
    }

    @Test
    fun `head card rotates within backdrop tier`() {
        // 画质档内随机：全是横版图卡（同一档）时，头部卡应跨多次调用轮换，
        // 而不是被评分 / 简介钉死。
        val entries = (1..8).map { entry("i$it", "b$it") }
        val firstIds = (1..30).map { shuffle(entries).first() }
        assertTrue(
            "档内头部卡应轮换，却总是 ${firstIds.first()}",
            firstIds.distinct().size > 1,
        )
    }

    @Test
    fun `empty and single tier pools are safe`() {
        // 空池返回空；全为无横版图（单档）时数量不变。
        assertEquals(emptyList<String>(), shuffle(emptyList()))
        val noBd = (1..5).map { entry("i$it", null) }
        assertEquals(5, shuffle(noBd).size)
    }
}