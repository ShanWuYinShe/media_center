package com.example.mediacenter.ui

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.example.mediacenter.MainActivity
import com.example.mediacenter.ui.MediaUiState
import com.example.mediacenter.ui.components.centeredLoading
import com.example.mediacenter.ui.components.dp
import com.example.mediacenter.ui.components.elevationCompat
import com.example.mediacenter.ui.components.frameMatch
import com.example.mediacenter.ui.components.label
import com.example.mediacenter.ui.components.primaryPill
import com.example.mediacenter.ui.components.rounded
import com.example.mediacenter.ui.components.roundedGradient
import com.example.mediacenter.ui.components.wrap
import com.example.mediacenter.ui.components.withTopMargin
import com.example.mediacenter.ui.theme.Colors
import com.example.mediacenter.ui.theme.HomeContinueTabId
import com.example.mediacenter.ui.theme.HomeFocusArea
import com.example.mediacenter.ui.theme.HomeFocusNoCategoryKey
import com.example.mediacenter.ui.home.cancelPendingCategorySelect
import com.example.mediacenter.ui.theme.HomeFocusTarget
import com.example.mediacenter.ui.views.WarningGlyphView

/** 当前错误遮罩对应的文案/标题/透明度:变化时先移除再重建,避免遮罩内容过期。 */
internal data class PlayerErrorOverlayKey(
    val error: String,
    val title: String,
    val translucent: Boolean,
)

internal fun MainActivity.setContent(view: View) {
    root.removeAllViews()
    playerRetryOverlay = null
    playerErrorOverlay = null
    playerErrorOverlayKey = null
    root.addView(view, frameMatch())
}

    // 播放等待遮罩:播放失败自动恢复显示「正在重试…」,播放页切清晰度显示
    // 「正在切换清晰度…」。旧实现只有恢复流程有提示,切档期间零反馈且旧画质
    // 继续播,用户以为按键失灵。
    // 遮罩结束(重建播放器或退出播放页)后移除。setContent 会清空 root,因此一并清引用。
internal fun MainActivity.updatePlayerRetryOverlay(show: Boolean, message: String = "正在重试…") {
        if (show) {
            if (playerRetryOverlay != null && playerRetryOverlayMessage == message) return
            playerRetryOverlay?.let { root.removeView(it) }
            val scrim = FrameLayout(this).apply {
                setBackgroundColor(Color.argb(140, 0, 0, 0))
                isClickable = false
                addView(
                    centeredLoading(message),
                    FrameLayout.LayoutParams(wrap(), wrap(), Gravity.CENTER),
                )
            }
            playerRetryOverlay = scrim
            playerRetryOverlayMessage = message
            root.addView(scrim, frameMatch())
        } else {
            playerRetryOverlay?.let { root.removeView(it) }
            playerRetryOverlay = null
            playerRetryOverlayMessage = null
        }
    }

    /**
     * 播放页错误遮罩(播放失败且没有 details 信息可退,或切清晰度失败旧流仍在播):
     * 标题与「重试」动作由调用方按场景传入——切档失败显示「切换清晰度失败」且重试
     * 重切目标 qn,普通播放失败显示「播放失败」且重试清错误重建播放器。
     * 用户按 BACK 先收起本遮罩,再按才退出播放页。
     */
internal fun MainActivity.updatePlayerErrorOverlay(
    error: String?,
    title: String = "播放失败",
    translucent: Boolean = false,
    onRetry: () -> Unit = { viewModel.dismissPlaybackError() },
) {
    if (error == null) {
        playerErrorOverlay?.let { root.removeView(it) }
        playerErrorOverlay = null
        playerErrorOverlayKey = null
        return
    }
    // 遮罩已存在时只有在「文案/标题/透明度」都未变才复用;旧实现一律早退,
        // 切档失败 → 自动恢复再失败的第二次错误换了文案,遮罩仍停留在旧标题/旧重试语义。
        val key = PlayerErrorOverlayKey(error, title, translucent)
        if (playerErrorOverlay != null && playerErrorOverlayKey == key) return
        playerErrorOverlay?.let { root.removeView(it) }
        playerErrorOverlay = null
        playerErrorOverlayKey = key
        val card = LinearLayout(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            orientation = LinearLayout.VERTICAL
            setPadding(dp(44), dp(40), dp(44), dp(36))
            background = roundedGradient(Colors.SURFACE_FOCUSED, Colors.SURFACE_ELEVATED, 30, 1, Colors.GlassBorder)
            minimumWidth = dp(360)
            elevationCompat(dp(18).toFloat())
        }
        val iconWrap = FrameLayout(this).apply {
            background = rounded(Colors.GlassFill, 999, 1, Colors.GlassBorder)
        }
        iconWrap.addView(WarningGlyphView(this), FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        card.addView(iconWrap, LinearLayout.LayoutParams(dp(64), dp(64)))
        card.addView(
            label(title, 20f, Colors.TEXT_PRIMARY, bold = true, maxLines = 1).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(wrap(), wrap()).withTopMargin(dp(16)),
        )
        card.addView(
            label(error, 15f, Colors.TEXT_SECONDARY, maxLines = 3).apply {
                gravity = Gravity.CENTER
                maxWidth = dp(320)
                setLineSpacing(dp(3).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(wrap(), wrap()).withTopMargin(dp(8)),
        )
        val retry = primaryPill("重试", heightDp = 50, horizontalPaddingDp = 40, onClick = onRetry)
        card.addView(retry, LinearLayout.LayoutParams(wrap(), dp(50)).withTopMargin(dp(24)))
        val scrim = FrameLayout(this).apply {
            // 切档失败时旧流仍在播:遮罩半透明(alpha 120),不把画面压成全黑;
            // 普通播放失败画面本就是黑的,保持 alpha 200 让错误卡片更突出。
            setBackgroundColor(Color.argb(if (translucent) 120 else 200, 0, 0, 0))
            isClickable = true
            addView(card, FrameLayout.LayoutParams(wrap(), wrap(), Gravity.CENTER))
        }
        playerErrorOverlay = scrim
        root.addView(scrim, frameMatch())
        retry.post { retry.requestFocus() }
    }

/**
 * 关闭搜索面板(BACK /「取消」):面板里已是搜索结果时先恢复当前分类内容
 * (ViewModel 显式清 query 并复用分类缓存),再把焦点交回分类 chip。
 * 恢复分类后 state 会经 StateFlow 触发重绘;这里不要再调 invalidateUi,
 * 否则会先用旧 state(关键词仍非空)重绘一帧,出现闪烁。
 */
internal fun MainActivity.closeSearchPanel() {
    searchVisible = false
    cancelPendingCategorySelect()
    val state = currentState
    val categoryId = state.selectedCategoryId
        ?.takeIf { id -> id == HomeContinueTabId || state.categories.any { it.id == id } }
        ?: rememberedCategoryId
        ?: state.categories.firstOrNull()?.id
    if (state.query.isNotBlank()) {
        if (categoryId != null) {
            // 先记下焦点目标再让 ViewModel 恢复分类:恢复后的 render 直接落到该 chip。
            rememberedCategoryId = categoryId
            homeFocusArea = HomeFocusArea.Category
            pendingHomeFocus = HomeFocusTarget.Category(categoryId)
        }
        viewModel.closeSearch()
        return
    }
    // 只是打开面板未搜索:直接重绘首页,焦点回当前分类 chip。
    homeFocusArea = HomeFocusArea.Category
    pendingHomeFocus = homeDefaultCategoryTarget(state)
    invalidateUi()
}

/**
 * 打开独立设置页:清掉首页网格引用(设置页由 render 路由整屏渲染),焦点由设置页自身
 * 落到「返回」按钮。
 */
internal fun MainActivity.openSettings() {
    cancelPendingCategorySelect()
    settingsVisible = true
    invalidateUi()
}

/**
 * 关闭设置页(BACK /「返回」):回首页并把焦点交回顶栏「设置」按钮。
 * 与 closeSearchPanel 一致:先记下 pendingHomeFocus,render 时由 registerFocusTarget 直接落焦,
 * 不额外 invalidateUi 二次重建。
 */
internal fun MainActivity.closeSettings() {
    settingsVisible = false
    homeFocusArea = HomeFocusArea.Search
    pendingHomeFocus = HomeFocusTarget.Settings
    invalidateUi()
}

internal fun MainActivity.requestHomeFocus(target: HomeFocusTarget) {
        pendingHomeFocus = target
        if (target is HomeFocusTarget.Video) {
            val adapter = homeVideoAdapter
            val recycler = homeVideoRecycler
            val index = adapter?.indexOfVideo(target.id) ?: -1
            if (recycler != null && adapter != null && index >= 0) {
                adapter.requestFocusOn(target)
                recycler.scrollToPosition(index)
                recycler.post {
                    root.findViewWithTag<View>(target.viewTag())?.let { view ->
                        if (view.requestFocus()) pendingHomeFocus = null
                    }
                }
                return
            }
        }
        val view = root.findViewWithTag<View>(target.viewTag())
        if (view != null) {
            view.requestFocus()
            pendingHomeFocus = null
            return
        }
        invalidateUi()
    }

internal fun MainActivity.homeFocusTargetFor(state: MediaUiState): HomeFocusTarget? {
    pendingHomeFocus?.let { return it }
    return when {
        homeFocusArea == HomeFocusArea.Video -> {
            val rememberedVideoId = rememberedVideoFocusByCategory[homeCategoryKey(state)]
            rememberedVideoId
                ?.takeIf { id -> state.items.any { it.id == id } }
                ?.let(HomeFocusTarget::Video)
                ?: state.items.firstOrNull()?.id?.let(HomeFocusTarget::Video)
        }
        homeFocusArea == HomeFocusArea.Search -> HomeFocusTarget.Search
        else -> homeDefaultCategoryTarget(state)
    }
}

/**
 * 首页分类栏的默认焦点目标:当前分类 → 记住的分类 → 首个分类。
 * categories 为空(首屏分类加载失败)时把焦点落到占位 chip(tag = HomeFocusNoCategoryKey),
 * 保证分类栏有初始焦点——遥控器左键连按 5 次即可调出系统诊断弹窗排查。
 */
internal fun MainActivity.homeDefaultCategoryTarget(state: MediaUiState): HomeFocusTarget? {
    if (state.selectedCategoryId == HomeContinueTabId) {
        return HomeFocusTarget.Category(HomeContinueTabId)
    }
    val categoryId = state.selectedCategoryId
        ?.takeIf { id -> state.categories.any { it.id == id } }
        ?: rememberedCategoryId?.takeIf { id -> state.categories.any { it.id == id } }
        ?: state.categories.firstOrNull()?.id
    return categoryId?.let { HomeFocusTarget.Category(it) }
        ?: if (state.categories.isEmpty()) HomeFocusTarget.Category(HomeFocusNoCategoryKey) else null
}

/**
 * 焦点记忆的分组键:分类浏览按分类 id;搜索结果面板内按关键词单独记忆,
 * 不与分类浏览的卡片记忆混用。
 */
internal fun MainActivity.homeCategoryKey(state: MediaUiState): String {
    return if (state.query.isNotBlank()) "search:${state.query}" else state.selectedCategoryId ?: HomeFocusNoCategoryKey
}
