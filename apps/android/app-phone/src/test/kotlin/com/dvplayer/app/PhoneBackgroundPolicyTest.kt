package com.dvplayer.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 前后台暂停 / 恢复判据单测（[pauseForBackgroundDue] / [resumeFromBackgroundDue]）：
 * 进后台只在「正在播」时暂停并记 pausedByBackground；回前台只恢复「我们替用户
 * 暂停的」——用户手选的暂停不被夺回，会话已关不恢复。口径与 TV 端同名判据一致。
 */
class PhoneBackgroundPolicyTest {

    @Test
    fun `正在播时进后台要暂停`() {
        assertTrue(pauseForBackgroundDue(paused = false, ended = false))
    }

    @Test
    fun `用户已暂停时不记后台暂停`() {
        assertFalse(pauseForBackgroundDue(paused = true, ended = false))
    }

    @Test
    fun `播完不暂停也不记`() {
        assertFalse(pauseForBackgroundDue(paused = false, ended = true))
    }

    @Test
    fun `记了后台暂停才自动恢复`() {
        assertTrue(resumeFromBackgroundDue(pausedByBackground = true, closed = false))
    }

    @Test
    fun `用户手动暂停回前台不自动播放`() {
        assertFalse(resumeFromBackgroundDue(pausedByBackground = false, closed = false))
    }

    @Test
    fun `会话已关不恢复`() {
        assertFalse(resumeFromBackgroundDue(pausedByBackground = true, closed = true))
    }
}