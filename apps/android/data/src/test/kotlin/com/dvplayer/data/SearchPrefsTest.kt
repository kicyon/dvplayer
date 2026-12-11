package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchPrefsTest {

    @Test
    fun `new word goes to the front`() {
        assertEquals(
            listOf("沙丘", "诺兰"),
            SearchPrefs.merge(listOf("诺兰"), "沙丘"),
        )
    }

    @Test
    fun `duplicate is ignored case insensitively`() {
        assertEquals(
            listOf("Dune", "诺兰"),
            SearchPrefs.merge(listOf("诺兰", "dune"), "Dune"),
        )
    }

    @Test
    fun `typing prefix collapses to the finished word`() {
        // 防抖会把「沙」搜一遍，但历史里不该同时留「沙」和「沙丘」。
        assertEquals(listOf("沙丘"), SearchPrefs.merge(listOf("沙"), "沙丘"))
        // 反过来：已经搜过「沙丘2」再搜「沙丘」，不能把更长的旧词删掉。
        assertEquals(listOf("沙丘", "沙丘2"), SearchPrefs.merge(listOf("沙丘2"), "沙丘"))
        // 带空格的关键词走同一条规则。
        assertEquals(listOf("4K 原盘"), SearchPrefs.merge(listOf("4K"), "4K 原盘"))
    }

    @Test
    fun `history is capped`() {
        val full = (1..SearchPrefs.LIMIT).map { "w$it" }
        val next = SearchPrefs.merge(full, "new")
        assertEquals(SearchPrefs.LIMIT, next.size)
        assertEquals("new", next.first())
        assertEquals("w${SearchPrefs.LIMIT - 1}", next.last())
    }

    @Test
    fun `blank input changes nothing`() {
        assertEquals(listOf("沙丘"), SearchPrefs.merge(listOf("沙丘"), "   "))
    }
}
