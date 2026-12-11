package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 续播条目淘汰规划的回归：条数上限、无时间戳旧条目最先淘汰、相同时间戳的
 * 稳定口径都钉在这里，防止存储单调堆积的缺陷（item 167）回潮。
 */
class PlaybackEvictionTest {

    private val limit = 500

    @Test
    fun `空表不淘汰`() {
        assertEquals(emptyList<String>(), PlaybackEviction.toEvict(emptyMap(), limit))
        // 上限为 0 且没有条目时同样不淘汰。
        assertEquals(emptyList<String>(), PlaybackEviction.toEvict(emptyMap(), 0))
    }

    @Test
    fun `恰好上限不淘汰`() {
        val entries = (1..limit).associate { "url$it" to it.toLong() }
        assertEquals(entries.size, limit)
        assertEquals(emptyList<String>(), PlaybackEviction.toEvict(entries, limit))
    }

    @Test
    fun `超限只删多出来的条数`() {
        val entries = (1..(limit + 3)).associate { "url$it" to it.toLong() }
        val evict = PlaybackEviction.toEvict(entries, limit)
        assertEquals(3, evict.size)
    }

    @Test
    fun `超限删最旧的条目`() {
        // url1 最旧、url3 最新；上限 2 时删 url1。
        val entries = mapOf(
            "url1" to 1_000L,
            "url2" to 2_000L,
            "url3" to 3_000L,
        )
        assertEquals(listOf("url1"), PlaybackEviction.toEvict(entries, 2))
    }

    @Test
    fun `无时间戳的旧条目最先淘汰`() {
        // 三条旧数据（无 ts）+ 两条新数据；上限 3 时三条旧的全删、新的一条不动。
        val entries = mapOf(
            "old-a" to null,
            "old-b" to null,
            "old-c" to null,
            "new-a" to 5_000L,
            "new-b" to 6_000L,
        )
        assertEquals(listOf("old-a", "old-b", "old-c"), PlaybackEviction.toEvict(entries, 2))
    }

    @Test
    fun `时间戳相同按 URL 字典序升序淘汰`() {
        // 稳定口径：同 ts 时字典序小的先删。
        val entries = mapOf(
            "b" to 100L,
            "a" to 100L,
            "c" to 100L,
            "d" to 50L,
        )
        assertEquals(listOf("d", "a"), PlaybackEviction.toEvict(entries, 2))
    }

    @Test
    fun `淘汰结果是最旧在前且不含其余条目`() {
        val entries = mapOf(
            "mid" to 200L,
            "old" to 100L,
            "new" to 300L,
            "legacy" to null,
        )
        assertEquals(listOf("legacy", "old"), PlaybackEviction.toEvict(entries, 2))
    }

    @Test
    fun `每个条目对应 pos 与 ts 成对的两个键`() {
        assertEquals(listOf("pos:u", "ts:u"), PlaybackEviction.keysOf("u"))
        assertEquals("pos:u", PlaybackEviction.posKey("u"))
        assertEquals("ts:u", PlaybackEviction.tsKey("u"))
    }

    @Test
    fun `淘汰列表里的 URL 都能取出成对的 pos 与 ts 键`() {
        val entries = (1..(limit + 2)).associate { "url$it" to it.toLong() }
        val evict = PlaybackEviction.toEvict(entries, limit)
        assertEquals(2, evict.size)
        for (url in evict) {
            val keys = PlaybackEviction.keysOf(url)
            assertEquals(2, keys.size)
            assertEquals(PlaybackEviction.posKey(url), keys[0])
            assertEquals(PlaybackEviction.tsKey(url), keys[1])
        }
    }

    @Test
    fun `淘汰规划不改动输入`() {
        val entries = linkedMapOf(
            "a" to 2L,
            "b" to 1L,
            "c" to 3L,
        )
        val snapshot = entries.toMap()
        PlaybackEviction.toEvict(entries, 1)
        assertEquals(snapshot, entries)
    }
}