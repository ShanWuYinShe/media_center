package com.example.mediacenter.update

/**
 * 更新检查启动 / 结果提示的页面守卫(纯逻辑,便于单测)。
 *
 * 播放中、详情页、搜索页可见时不启动检查、结果先推迟回首页再弹,避免弹窗打断
 * 观看;设置页同样挡自动检查,但手动检查(manual=true)是用户在设置页(或系统
 * 诊断弹窗)里明确点击的操作,必须在当前页面直接发起并得到反馈,故仅豁免
 * 设置页一项——播放中/详情/搜索页仍挡,手动检查也不会在播放时弹窗。
 */
internal object UpdateCheckGuard {
    /** 当前页面是否挡住本次更新检查启动 / 结果提示。 */
    fun isBlocked(
        playing: Boolean,
        selected: Boolean,
        searchVisible: Boolean,
        settingsVisible: Boolean,
        manual: Boolean,
    ): Boolean = playing || selected || searchVisible || (settingsVisible && !manual)
}
