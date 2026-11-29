package com.example.mediacenter.ui.components

import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import com.example.mediacenter.MainActivity
import com.example.mediacenter.ui.homeDefaultCategoryTarget
import com.example.mediacenter.ui.requestHomeFocus
import com.example.mediacenter.ui.theme.HomeFocusArea
import com.example.mediacenter.ui.theme.HomeFocusTarget
import com.example.mediacenter.ui.components.dp
import com.example.mediacenter.ui.components.label
import com.example.mediacenter.ui.components.pill
import com.example.mediacenter.ui.components.primaryPill
import com.example.mediacenter.ui.components.rounded
import com.example.mediacenter.ui.components.roundedGradient
import com.example.mediacenter.ui.components.wrap
import com.example.mediacenter.ui.theme.Colors
import com.example.mediacenter.ui.views.WarningGlyphView

internal fun MainActivity.centeredLoading(text: String): View {
        val card = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(28), dp(18), dp(28), dp(18))
            background = rounded(Colors.GlassFillStrong, 28, 1, Colors.GlassBorder)
        }
        card.addView(
            ProgressBar(this).apply { contentDescription = "正在加载" },
            LinearLayout.LayoutParams(dp(42), dp(42)),
        )
        card.addView(label(text, 16f, Colors.TEXT_SECONDARY, bold = true, maxLines = 1), LinearLayout.LayoutParams(wrap(), wrap()).withStartMargin(dp(14)))
        return centeredCard(card)
    }

internal fun MainActivity.loadingScrim(): View {
        val box = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(28), dp(18), dp(28), dp(18))
            background = rounded(Color.argb(184, 0, 0, 0), 999, 1, Colors.GlassBorder)
        }
        box.addView(
            ProgressBar(this).apply { contentDescription = "正在加载" },
            LinearLayout.LayoutParams(dp(28), dp(28)),
        )
        box.addView(label("正在加载…", 15f, Colors.TEXT_PRIMARY, bold = true, maxLines = 1), LinearLayout.LayoutParams(wrap(), wrap()).withStartMargin(dp(12)))
        return box
    }

internal fun MainActivity.errorState(message: String, onRetry: () -> Unit, autoRetrying: Boolean = false): View {
        val card = LinearLayout(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            orientation = LinearLayout.VERTICAL
            // 首页错误态可用高度只有 ≈343dp(顶栏+分类标题之后),旧 padding
            // 让卡片高达 ≈334dp、elevation 阴影被 body 裁掉;收敛 padding 留出边距。
            setPadding(dp(32), dp(28), dp(32), dp(26))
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
            label("加载失败", 20f, Colors.TEXT_PRIMARY, bold = true, maxLines = 1).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(wrap(), wrap()).withTopMargin(dp(16)),
        )
        card.addView(
            label(message, 15f, Colors.TEXT_SECONDARY, maxLines = 3).apply {
                gravity = Gravity.CENTER
                maxWidth = dp(320)
                setLineSpacing(dp(3).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(wrap(), wrap()).withTopMargin(dp(8)),
        )
        if (autoRetrying) {
            // 自动重试中:展示进度而非手动按钮,且不抢占焦点——让焦点留在
            // 分类栏(占位 chip),遥控器左键连按 5 次仍可调出系统诊断弹窗。
            val retrying = pill(
                text = "自动重试中…",
                selected = false,
                heightDp = 50,
                horizontalPaddingDp = 40,
                onClick = {},
            ).apply {
                isFocusable = false
                isClickable = false
            }
            card.addView(retrying, LinearLayout.LayoutParams(wrap(), dp(50)).withTopMargin(dp(24)))
        } else {
            val retry = primaryPill(
                "重试",
                heightDp = 50,
                horizontalPaddingDp = 40,
                onFocusChange = { focused ->
                    if (focused) homeFocusArea = HomeFocusArea.Video
                },
                onClick = onRetry,
            ).apply {
                tag = "error_action"
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        if (currentState.query.isNotBlank()) {
                            homeFocusArea = HomeFocusArea.Search
                            requestHomeFocus(HomeFocusTarget.Search)
                            true
                        } else {
                            homeDefaultCategoryTarget(currentState)?.let { target ->
                                homeFocusArea = HomeFocusArea.Category
                                requestHomeFocus(target)
                                true
                            } ?: false
                        }
                    } else false
                }
            }
            card.addView(retry, LinearLayout.LayoutParams(wrap(), dp(50)).withTopMargin(dp(24)))
            // 不在这里主动 requestFocus:首页的初始焦点由 renderHome 的 registerFocusTarget
            // 统一决定(分类 chip / 占位 chip),否则错误卡片会抢走分类栏焦点,
            // 遥控器「最左分类连按左键 5 次」的诊断入口随之失效。DOWN 键仍可从分类栏落到本按钮。
        }
        return centeredCard(card)
    }

internal fun MainActivity.errorInline(message: String, onRetry: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        // 详情信息列只有 ≈401dp,减去「重试」胶囊后 2 行仅 ≈40 字,异常文案常更长;
        // 放宽到 3 行避免关键错误信息被省略。
        row.addView(label(message, 14f, Colors.TEXT_DANGER, maxLines = 3), LinearLayout.LayoutParams(0, wrap(), 1f))
        row.addView(pill("重试", selected = false, heightDp = 48, horizontalPaddingDp = 18, onClick = onRetry), LinearLayout.LayoutParams(wrap(), dp(48)).withStartMargin(dp(12)))
        return row
    }

internal fun MainActivity.homeInlineError(message: String): View {
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = rounded(Color.argb(210, 14, 16, 20), 22, 1, Colors.GlassBorder)
            addView(label(message, 14f, Colors.TEXT_PRIMARY, bold = true, maxLines = 2), LinearLayout.LayoutParams(match(), wrap()))
        }
    }

internal fun MainActivity.emptyState(
    message: String,
    detail: String? = null,
    action: Pair<String, (() -> Unit)>? = null,
): View {
        val card = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.VERTICAL
            setPadding(dp(34), dp(26), dp(34), dp(26))
            background = rounded(Colors.GlassFill, 28, 1, Colors.GlassBorder)
        }
        card.addView(label(message, 18f, Colors.TEXT_TERTIARY, bold = true, maxLines = 1), linearWrap())
        val sub = detail ?: "换个分类或关键词试试"
        card.addView(label(sub, 13f, Colors.TEXT_TERTIARY, maxLines = 1), LinearLayout.LayoutParams(wrap(), wrap()).withTopMargin(dp(8)))
        // 空态恢复动作(如"清除筛选")：给用户一个可聚焦的直接出口，
        // 不用靠猜"按上键回到筛选栏"。
        if (action != null) {
            val actionPill = pill(
                action.first,
                selected = false,
                heightDp = 48,
                horizontalPaddingDp = 24,
                onFocusChange = { focused ->
                    if (focused) homeFocusArea = HomeFocusArea.Video
                },
                onClick = action.second,
            ).apply {
                tag = "empty_action"
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        if (currentState.query.isNotBlank()) {
                            // 搜索空态 UP 回面板顶栏「搜索」按钮(与 errorState 分流一致)。
                            homeFocusArea = HomeFocusArea.Search
                            requestHomeFocus(HomeFocusTarget.Search)
                            true
                        } else {
                            homeDefaultCategoryTarget(currentState)?.let { target ->
                                homeFocusArea = HomeFocusArea.Category
                                requestHomeFocus(target)
                                true
                            } ?: false
                        }
                    } else false
                }
            }
            card.addView(
                actionPill,
                LinearLayout.LayoutParams(wrap(), dp(48)).withTopMargin(dp(16)),
            )
        }
        return centeredCard(card)
    }

internal fun MainActivity.centeredCard(card: View): FrameLayout {
        return FrameLayout(this).apply {
            addView(card, FrameLayout.LayoutParams(wrap(), wrap(), Gravity.CENTER))
        }
    }
