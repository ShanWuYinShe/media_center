package com.example.mediacenter.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckGuardTest {
    private fun blocked(
        playing: Boolean = false,
        selected: Boolean = false,
        searchVisible: Boolean = false,
        settingsVisible: Boolean = false,
        manual: Boolean = false,
    ): Boolean = UpdateCheckGuard.isBlocked(
        playing = playing,
        selected = selected,
        searchVisible = searchVisible,
        settingsVisible = settingsVisible,
        manual = manual,
    )

    @Test
    fun `手动检查在设置页应发起检查`() {
        // 回归:设置页点「检查更新」时 settingsVisible=true,旧守卫无条件 return,
        // 无 Toast、无请求、无弹窗;手动检查必须豁免设置页这一项。
        assertFalse(blocked(settingsVisible = true, manual = true))
    }

    @Test
    fun `自动检查在设置页仍被挡`() {
        assertTrue(blocked(settingsVisible = true, manual = false))
    }

    @Test
    fun `手动检查在播放详情搜索页仍被挡`() {
        // 豁免只限设置页:手动检查不得在播放中弹窗打断观看。
        assertTrue(blocked(playing = true, manual = true))
        assertTrue(blocked(selected = true, manual = true))
        assertTrue(blocked(searchVisible = true, manual = true))
        assertTrue(blocked(settingsVisible = true, searchVisible = true, manual = true))
    }

    @Test
    fun `首页无遮挡时自动与手动检查都放行`() {
        assertFalse(blocked(manual = false))
        assertFalse(blocked(manual = true))
    }
}
