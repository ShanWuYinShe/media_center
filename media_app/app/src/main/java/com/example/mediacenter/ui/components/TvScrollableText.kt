package com.example.mediacenter.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.mediacenter.ui.theme.FocusBorder
import com.example.mediacenter.ui.theme.TextPrimary
import kotlinx.coroutines.launch

/**
 * 弹窗里的长文本(完整简介/应用日志/更新说明)：可滚动 + 可被遥控器滚动。
 * 普通 verticalScroll(Text) 对 D-pad 无效——文本内部没有可聚焦节点，
 * 遥控器永远滚不动，超出首屏的内容在 TV 上等于不可读。
 *
 * 本组件把容器自身设为 focusable，聚焦时上/下键步进滚动；
 * onPreviewKeyEvent 放在 focusable 之前(祖先位置)才能在隧穿阶段收到按键。
 * 聚焦时外圈画 2dp 近白外框(项目统一焦点态):否则焦点落在正文上时没有任何
 * 视觉反馈,用户按方向键只看到文字在动,不知道焦点在哪。
 */
@Composable
fun TvScrollableText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = TextPrimary,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    maxHeight: Dp? = null,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    // 滚动步长按 density 换算:写死像素在 4K/高密度盒子上每键只滚约半行
    val scrollStepPx = with(LocalDensity.current) { ScrollStepDp.toPx() }
    val heightModifier = if (maxHeight != null) Modifier.requiredHeightIn(max = maxHeight) else Modifier
    var focused by remember { mutableStateOf(false) }
    // 外框画在正文外圈(常驻 2dp 内边距给框留位,聚焦前后布局不跳动)。
    Box(
        modifier = modifier
            .then(heightModifier)
            .onFocusChanged { focused = it.isFocused }
            .then(
                if (focused) Modifier.border(2.dp, FocusBorder, RoundedCornerShape(8.dp)) else Modifier,
            )
            .padding(2.dp),
    ) {
        Text(
            text = text,
            color = color,
            style = style,
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    // 滚动到边界时放行按键：否则焦点被困在文本里，
                    // 无法继续向下/向上走出正文回到弹窗按钮。
                    when (e.key) {
                        Key.DirectionDown -> if (scrollState.canScrollForward) {
                            scope.launch { scrollState.animateScrollBy(scrollStepPx) }
                            true
                        } else false
                        Key.DirectionUp -> if (scrollState.canScrollBackward) {
                            scope.launch { scrollState.animateScrollBy(-scrollStepPx) }
                            true
                        } else false
                        else -> false
                    }
                }
                .verticalScroll(scrollState)
                .focusable(),
        )
    }
}

/** 每次按键的滚动步长:约两行正文,按 density 换算成像素。 */
private val ScrollStepDp = 40.dp
