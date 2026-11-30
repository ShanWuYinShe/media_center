package com.example.mediacenter.ui.settings

import android.app.Dialog
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.example.mediacenter.BuildConfig
import com.example.mediacenter.MainActivity
import com.example.mediacenter.data.PlaybackPositionStore
import com.example.mediacenter.data.WatchHistory
import com.example.mediacenter.log.AppLog
import com.example.mediacenter.net.PreferredIpStore
import com.example.mediacenter.player.LegacyPlaybackMediaCache
import com.example.mediacenter.ui.applySafeDialogLayout
import com.example.mediacenter.ui.closeSettings
import com.example.mediacenter.ui.runCatchingCancellable
import com.example.mediacenter.ui.setContent
import com.example.mediacenter.ui.showSystemInfoDialog
import com.example.mediacenter.ui.components.appBackground
import com.example.mediacenter.ui.components.dp
import com.example.mediacenter.ui.components.frameMatch
import com.example.mediacenter.ui.components.label
import com.example.mediacenter.ui.components.linearMatch
import com.example.mediacenter.ui.components.match
import com.example.mediacenter.ui.components.pill
import com.example.mediacenter.ui.components.primaryPill
import com.example.mediacenter.ui.components.rounded
import com.example.mediacenter.ui.components.wrap
import com.example.mediacenter.ui.components.withEndMargin
import com.example.mediacenter.ui.components.withTopMargin
import com.example.mediacenter.ui.theme.Colors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 独立设置页(ScrollView + LinearLayout + 分区标题 + 行,行高 ≥48dp):
 * 「关于」「网络加速」「版本更新」「数据」「诊断」五个分区,与 normal 的 SettingsScreen 同语义。
 * 每个破坏性操作(清记录/清缓存/清日志)都经二次确认弹窗,且确认弹窗默认焦点在「取消」。
 * 由顶栏「设置」进入;BACK 回首页并把焦点交回「设置」按钮(MainActivity.render 路由)。
 */
internal fun MainActivity.renderSettings() {
    val screen = FrameLayout(this).apply { background = appBackground() }
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(48), dp(24), dp(48), dp(32))
    }
    val scroll = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        clipChildren = true
        clipToPadding = false
        addView(content, ViewGroup.LayoutParams(match(), wrap()))
    }
    screen.addView(scroll, frameMatch())

    // 首个操作行(网络测速):「返回」按 DOWN 直接落到它;在 backButton 之前声明供监听器捕获。
    var firstActionRef: View? = null
    val scope = lifecycleScope

    // ── 顶栏:返回 + 标题 + 操作反馈(固定在标题行右侧,列表再长也能看到) ──
    val header = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }
    val backButton = pill(
        "返回",
        selected = false,
        heightDp = 48,
        horizontalPaddingDp = 20,
        onClick = { closeSettings() },
    ).apply {
        tag = "settings:back"
        setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                firstActionRef?.requestFocus() == true
            } else {
                false
            }
        }
    }
    header.addView(backButton, LinearLayout.LayoutParams(wrap(), dp(48)).withEndMargin(dp(18)))
    header.addView(label("设置", 32f, Colors.TEXT_PRIMARY, bold = true, maxLines = 1), LinearLayout.LayoutParams(wrap(), wrap()))
    header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    val feedback = label("", 15f, Colors.TEXT_TERTIARY, maxLines = 2).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
    header.addView(feedback, LinearLayout.LayoutParams(0, wrap(), 0.45f))
    content.addView(header, linearMatch())

    // 延迟清除反馈文案(4s),不常驻。
    val clearFeedback = Runnable { feedback.text = "" }
    fun say(message: String) {
        feedback.text = message
        feedback.removeCallbacks(clearFeedback)
        feedback.postDelayed(clearFeedback, 4_000)
    }

    fun sectionTitle(text: String) {
        content.addView(
            label(text, 18f, Colors.TEXT_SECONDARY, bold = true, maxLines = 1),
            LinearLayout.LayoutParams(match(), wrap()).withTopMargin(dp(20)),
        )
    }

    /** 信息行:左 label(灰)+ 右 value(白);返回 value 视图供异步回填。 */
    fun infoRow(title: String, value: String, highlight: Boolean = false): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        row.addView(
            label(title, 16f, Colors.TEXT_SECONDARY, maxLines = 1),
            LinearLayout.LayoutParams(0, wrap(), 0.4f),
        )
        val valueView = label(value, 16f, if (highlight) Colors.APPLE_BLUE else Colors.TEXT_PRIMARY, maxLines = 2).apply {
            gravity = Gravity.END
        }
        row.addView(valueView, LinearLayout.LayoutParams(0, wrap(), 0.6f).withEndMargin(0))
        content.addView(row, linearMatch())
        return valueView
    }

    /**
     * 操作行:整行可聚焦胶囊(透明底 + 行内分隔,焦点态 Apple Blue + 外框),
     * 文案左对齐、右侧「›」指示;busy 时保持可聚焦但文案变灰,避免 D-pad 丢焦。
     */
    fun actionRow(text: String, onClick: () -> Unit): TextView {
        val row = pill(text, selected = false, heightDp = 48, horizontalPaddingDp = 20, onClick = onClick).apply {
            // 左对齐(默认 pill 居中):像"列表项"而不是按钮。
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(20), 0, dp(20), 0)
        }
        content.addView(row, linearMatch().withTopMargin(dp(4)))
        if (firstActionRef == null) firstActionRef = row
        return row
    }

    /** 破坏性操作二次确认:默认焦点在「取消」,确认必须先右移再按 OK。 */
    fun confirm(title: String, message: String, onConfirm: () -> Unit) {
        val activity = this
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(false)
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(28), dp(24), dp(28), dp(24))
                background = rounded(Colors.SURFACE_ELEVATED, 24, 1, Colors.GlassBorder)
            }
            card.addView(label(title, 22f, Colors.TEXT_PRIMARY, bold = true, maxLines = 2), linearMatch())
            card.addView(
                label(message, 16f, Colors.TEXT_SECONDARY, maxLines = 4),
                LinearLayout.LayoutParams(match(), wrap()).withTopMargin(dp(12)),
            )
            val actions = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            val ok = primaryPill("确认", heightDp = 48, horizontalPaddingDp = 28) {
                dismiss()
                onConfirm()
            }
            val cancel = pill("取消", selected = false, heightDp = 48, horizontalPaddingDp = 28) { dismiss() }
            actions.addView(ok, LinearLayout.LayoutParams(wrap(), dp(48)).withEndMargin(dp(12)))
            actions.addView(cancel, LinearLayout.LayoutParams(wrap(), dp(48)))
            card.addView(actions, LinearLayout.LayoutParams(match(), wrap()).withTopMargin(dp(18)))
            setContentView(card)
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            applySafeDialogLayout(0.46f)
            cancel.post { cancel.requestFocus() }
        }
        // 登记到 Activity:onDestroy 统一 dismiss,页面还在但 Activity 已销毁时避免 WindowLeaked。
        settingsDialogs.add(dialog)
        dialog.show()
    }

    // ── IO 包装:磁盘操作统一放 IO 线程,回主线程给反馈 ──
    fun io(work: () -> String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(work).getOrElse { it.message ?: "操作失败" } }
            say(result)
        }
    }

    // ── 关于 ──
    sectionTitle("关于")
    infoRow("版本", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
    infoRow("视频源", viewModel.state.value.providers.firstOrNull { it.id == viewModel.state.value.currentProvider }?.name ?: viewModel.state.value.currentProvider)
    infoRow("服务端", BuildConfig.MEDIA_SERVER_URL)
    val serverVersionView = infoRow("服务端版本", "获取中…")
    scope.launch {
        // 取消友好:lifecycleScope 随 Activity 销毁取消时,不让 runCatching 吞掉 CancellationException
        // 后把「无法获取」回写到已销毁窗口的 View 上。
        val version = runCatchingCancellable { mediaApi.serverVersion() }.getOrNull()
        serverVersionView.text = version ?: "无法获取"
    }
    // 「关于」里只展示当前命中的节点状态;操作入口在下方同名分区,信息行换名避免重复。
    // statusText() 读 SharedPreferences(磁盘):主线程只建行,文案在 IO 线程取好后回填。
    val prefIpView = infoRow("优选节点", "获取中…")
    scope.launch {
        prefIpView.text = withContext(Dispatchers.IO) {
            runCatching { PreferredIpStore.statusText() }.getOrElse { "无法获取" }
        }
    }

    // ── 网络加速 ──
    sectionTitle("网络加速")
    // 自引用模式(与 Dialogs.showSystemInfoDialog 的 clearBtn 一致):先声明可空引用,
    // 点击时再读取,避免在自身初始化器里引用未初始化的 val。
    var speedRow: TextView? = null
    speedRow = actionRow("网络测速与节点优选") {
        val row = speedRow ?: return@actionRow
        row.text = "正在测速优选…"
        scope.launch {
            val status = runCatching { PreferredIpStore.retest() }.getOrElse { "测速失败" }
            row.text = "网络测速与节点优选"
            prefIpView.text = status
            say("测速完成")
        }
    }
    actionRow("清除优选 IP") {
        confirm("清除优选 IP", "将清空已测速排序的优选节点,下次网络请求重新走系统 DNS 并后台重新测速。") {
            scope.launch {
                val status = withContext(Dispatchers.IO) {
                    PreferredIpStore.clear()
                    PreferredIpStore.statusText()
                }
                prefIpView.text = status
                say("已清除")
            }
        }
    }

    // ── 版本更新 ──
    sectionTitle("版本更新")
    actionRow("检查更新") {
        // 手动检查:结果反馈由 MainActivity 的更新弹窗承接(已是最新/失败可重试)。
        // 检查中不改文案:maybeStartUpdateCheck 自身有「正在检查更新…」Toast 与并发守卫。
        checkUpdateManually()
    }
    actionRow("清除更新缓存") {
        confirm("清除更新缓存", "将删除已下载的 App 更新安装包。") {
            io {
                val dir = File(cacheDir, "app-updates")
                var n = 0
                dir.listFiles()?.forEach { file -> if (file.delete()) n++ }
                if (n > 0) "已清除 $n 个更新包" else "无更新缓存可清除"
            }
        }
    }

    // ── 数据 ──
    sectionTitle("数据")
    actionRow("清除断点续播记录") {
        confirm("清除断点续播记录", "将删除保存的播放位置,下次播放不会自动续播。") {
            io {
                PlaybackPositionStore.clear(this@renderSettings)
                "已清除"
            }
        }
    }
    actionRow("清除观看历史") {
        confirm("清除观看历史", "将清空首页的「继续观看」列表,播放位置记录保留。") {
            io {
                WatchHistory.clear(this@renderSettings)
                "已清除"
            }
            viewModel.refreshWatchHistory()
        }
    }
    actionRow("清除搜索历史") {
        confirm("清除搜索历史", "将清空搜索面板的「最近搜索」记录。") {
            viewModel.clearSearchHistory()
            say("已清除")
        }
    }
    // cacheSizeBytes 遍历缓存目录算占用:主线程扫缓存会卡顿,行文案在 IO 线程取好后回填。
    val cacheActionLabel = "清除播放缓存"
    val clearCacheRow = actionRow(cacheActionLabel) {
        confirm(
            "清除播放缓存",
            "将清空已缓存的播放媒体片段(预取与边看边存的部分),下次播放重新从网络加载。若正在播放,可能有短暂卡顿后自动恢复。",
        ) {
            io {
                val removed = LegacyPlaybackMediaCache.clearAll(this@renderSettings)
                when {
                    removed < 0 -> "清除播放缓存失败,请重试"
                    removed == 0 -> "播放缓存已是空的"
                    else -> "已清除 $removed 条播放缓存"
                }
            }
        }
    }
    scope.launch {
        val sizeSuffix = withContext(Dispatchers.IO) {
            val bytes = runCatching { LegacyPlaybackMediaCache.cacheSizeBytes(this@renderSettings) }.getOrDefault(-1L)
            bytes.takeIf { it > 0 }?.let { b ->
                val mb = b / 1024 / 1024
                if (mb > 0) " (${mb}MB)" else " (<1MB)"
            }.orEmpty()
        }
        clearCacheRow.text = cacheActionLabel + sizeSuffix
    }

    // ── 诊断 ──
    sectionTitle("诊断")
    actionRow("查看日志") {
        scope.launch {
            val logs = withContext(Dispatchers.IO) { AppLog.tail(300) }
            showLogDialog(logs.ifBlank { "(空)" })
        }
    }
    actionRow("清除日志") {
        confirm("清除日志", "将删除本地日志文件,用于故障排查的日志将不可用。") {
            io {
                AppLog.clear()
                "已清除"
            }
        }
    }
    actionRow("系统诊断信息") {
        // 原弹窗的诊断行(API/厂商/型号/TLS/内存/缓存占用)保留为独立入口。
        showSystemInfoDialog()
    }

    // 初始焦点落「返回」;DOWN 进首个操作行(网络测速)。
    setContent(screen)
    backButton.post { backButton.requestFocus() }
}

/** 日志阅读弹窗:可滚动文本,UP/DOWN 步进滚动;关闭按钮默认聚焦。 */
internal fun MainActivity.showLogDialog(logs: String) {
    val activity = this
    val dialog = Dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(24))
            background = rounded(Colors.SURFACE_ELEVATED, 24, 1, Colors.GlassBorder)
        }
        card.addView(label("应用日志", 22f, Colors.TEXT_PRIMARY, bold = true, maxLines = 1), linearMatch())
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = true
            addView(
                label(logs, 14f, Colors.TEXT_SECONDARY, maxLines = Int.MAX_VALUE).apply { setLineSpacing(dp(3).toFloat(), 1f) },
                ViewGroup.LayoutParams(match(), wrap()),
            )
        }
        card.addView(scroll, LinearLayout.LayoutParams(match(), 0, 1f).withTopMargin(dp(12)))
        val scrollKeyListener = View.OnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN ->
                    if (scroll.canScrollVertically(1)) {
                        scroll.smoothScrollBy(0, dp(180)); true
                    } else false
                KeyEvent.KEYCODE_DPAD_UP ->
                    if (scroll.canScrollVertically(-1)) {
                        scroll.smoothScrollBy(0, -dp(180)); true
                    } else false
                else -> false
            }
        }
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val clear = pill("清除日志", selected = false, heightDp = 48, horizontalPaddingDp = 24) {
            dismiss()
            confirmFromDialog("清除日志", "将删除本地日志文件,用于故障排查的日志将不可用。") {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { AppLog.clear() }
                    Toast.makeText(this@showLogDialog, "日志已清除", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val close = primaryPill("关闭", heightDp = 48, horizontalPaddingDp = 28) { dismiss() }
        clear.setOnKeyListener(scrollKeyListener)
        close.setOnKeyListener(scrollKeyListener)
        actions.addView(clear, LinearLayout.LayoutParams(wrap(), dp(48)).withEndMargin(dp(12)))
        actions.addView(close, LinearLayout.LayoutParams(wrap(), dp(48)))
        card.addView(actions, LinearLayout.LayoutParams(match(), wrap()).withTopMargin(dp(14)))
        setContentView(card)
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        applySafeDialogLayout(0.62f, 0.72f)
        close.post { close.requestFocus() }
    }
    settingsDialogs.add(dialog)
    dialog.show()
}

/** 二次确认(供弹窗内复用):默认焦点在「取消」。 */
internal fun MainActivity.confirmFromDialog(title: String, message: String, onConfirm: () -> Unit) {
    val activity = this
    val dialog = Dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(false)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(24))
            background = rounded(Colors.SURFACE_ELEVATED, 24, 1, Colors.GlassBorder)
        }
        card.addView(label(title, 22f, Colors.TEXT_PRIMARY, bold = true, maxLines = 2), linearMatch())
        card.addView(
            label(message, 16f, Colors.TEXT_SECONDARY, maxLines = 4),
            LinearLayout.LayoutParams(match(), wrap()).withTopMargin(dp(12)),
        )
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val ok = primaryPill("确认", heightDp = 48, horizontalPaddingDp = 28) {
            dismiss()
            onConfirm()
        }
        val cancel = pill("取消", selected = false, heightDp = 48, horizontalPaddingDp = 28) { dismiss() }
        actions.addView(ok, LinearLayout.LayoutParams(wrap(), dp(48)).withEndMargin(dp(12)))
        actions.addView(cancel, LinearLayout.LayoutParams(wrap(), dp(48)))
        card.addView(actions, LinearLayout.LayoutParams(match(), wrap()).withTopMargin(dp(18)))
        setContentView(card)
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        applySafeDialogLayout(0.46f)
        cancel.post { cancel.requestFocus() }
    }
    settingsDialogs.add(dialog)
    dialog.show()
}

