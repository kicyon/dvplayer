package com.dvplayer.ui.phone.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 宫格滚动自动加载判定的纯函数单测：阈值触发、末页停止、
 * in-flight 去重、失败停手。
 */
class CategoryScreenAutoLoadLogicTest {

    @Test
    fun `triggers when last visible item enters the prefetch window`() {
        // 64 项（头部 + 筛选 + 60 条目 + 底部按钮 + 占位），预取 8：
        // 最后一个可见条目到 56 即触发。
        assertTrue(shouldAutoLoadMore(56, 64, hasMore = true, loading = false, blocked = false))
        assertTrue(shouldAutoLoadMore(63, 64, hasMore = true, loading = false, blocked = false))
        assertFalse(shouldAutoLoadMore(55, 64, hasMore = true, loading = false, blocked = false))
    }

    @Test
    fun `stops when there is no next page`() {
        assertFalse(shouldAutoLoadMore(63, 64, hasMore = false, loading = false, blocked = false))
    }

    @Test
    fun `does not trigger while a request is in flight`() {
        assertFalse(shouldAutoLoadMore(63, 64, hasMore = true, loading = true, blocked = false))
    }

    @Test
    fun `does not trigger after an auto-load failure until reset`() {
        assertFalse(shouldAutoLoadMore(63, 64, hasMore = true, loading = false, blocked = true))
    }

    @Test
    fun `nothing visible never triggers`() {
        assertFalse(shouldAutoLoadMore(-1, 64, hasMore = true, loading = false, blocked = false))
    }

    @Test
    fun `prefetch window is configurable`() {
        assertFalse(shouldAutoLoadMore(56, 64, true, false, false, prefetch = 4))
        assertTrue(shouldAutoLoadMore(60, 64, true, false, false, prefetch = 4))
    }
}