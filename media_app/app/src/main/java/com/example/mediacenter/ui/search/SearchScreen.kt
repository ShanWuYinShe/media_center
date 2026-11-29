package com.example.mediacenter.ui.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.mediacenter.data.MediaRepositoryHolder
import com.example.mediacenter.data.VideoSummary
import com.example.mediacenter.data.providerDisplayName
import com.example.mediacenter.ui.components.EmptyStateView
import com.example.mediacenter.ui.components.ErrorView
import com.example.mediacenter.ui.components.PagedVideoGrid
import com.example.mediacenter.ui.components.VideoGridSkeleton
import com.example.mediacenter.ui.components.TvBackButton
import com.example.mediacenter.ui.components.TvChip
import com.example.mediacenter.ui.components.TvIconButton
import com.example.mediacenter.ui.theme.AppleBlue
import com.example.mediacenter.ui.theme.DividerGray
import com.example.mediacenter.ui.theme.ScreenHorizontalPadding
import com.example.mediacenter.ui.theme.TextPrimary
import com.example.mediacenter.ui.theme.TextSecondary
import com.example.mediacenter.ui.theme.TextTertiary
import com.example.mediacenter.util.NetworkRestoreEffect
import kotlinx.coroutines.delay

// 搜索热词:TV 上用方向键输入很痛苦,空态展示常用词一键点选。
// 与 legacy 版保持一致。**面向 B 站全站搜索语义**:热词在服务端代理的是
// B 站官方全站搜索,泛类型词(动作/爱情等)会命中大量擦边内容(实测),
// 家庭场景不合适——改用演员名/片名/曲艺类名词,实测返回的均为电影
// 正片、京剧舞台、相声等家庭友好内容(线上实测 4 词全部 1000 条命中)。
private val SEARCH_HOT_KEYWORDS = listOf(
    "周星驰", "成龙", "李连杰", "经典电影", "老电影", "纪录片",
    "相声", "小品", "京剧", "春晚", "武侠", "战争片",
)

// YouTube 的检索面比影视目录宽;复用电影类型热词会让用户以为搜不到别的内容。
private val YOUTUBE_HOT_KEYWORDS = listOf(
    "音乐", "纪录片", "科技", "旅行", "美食", "学习", "游戏", "电影",
)

@Composable
fun SearchScreen(
    onVideoClick: (VideoSummary) -> Unit,
    onBack: () -> Unit,
    viewModel: SearchViewModel = viewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val provider = MediaRepositoryHolder.repository.currentProvider

    BackHandler(onBack = onBack)

    // 断网自动恢复:网络恢复且上次搜索失败时重发一次(用户已经提交过这个关键词)。
    NetworkRestoreEffect(onRestored = {
        if (state.error != null && state.query.length >= 2) viewModel.submit(state.query)
    })

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = ScreenHorizontalPadding, vertical = 24.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvBackButton(onClick = onBack)
            Text(
                text = "搜索",
                color = TextPrimary,
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.padding(start = 16.dp),
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = providerDisplayName(provider),
                color = TextSecondary,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        Spacer(Modifier.height(12.dp))
        // 进入搜索页即聚焦输入框：遥控器第一下 OK 直接弹出 IME，不用先找输入框
        val searchFocus = remember { FocusRequester() }
        // 单行 TextField 会把方向键当作光标移动消费:显式把 DOWN 交给
        // 热词/首个结果/空态重试,否则输入后遥控器永远出不了输入框。
        val firstHotFocus = remember { FocusRequester() }
        val firstResultFocus = remember { FocusRequester() }
        val emptyActionFocus = remember { FocusRequester() }
        // 热词点击后结果区(加载中)承接焦点:否则热词 chip 被移出组合,焦点
        // 会落回输入框重新弹出键盘,把结果/加载态整个遮住。
        val resultsFocus = remember { FocusRequester() }
        val keyboardController = LocalSoftwareKeyboardController.current
        var focusResultsAfterHotWord by remember { mutableStateOf(false) }
        // 点热词/历史 chip 就是一次显式提交:顺便把文本同步到输入框。
        fun submitKeyword(word: String) {
            keyboardController?.hide()
            focusResultsAfterHotWord = true
            viewModel.onQueryChange(word)
            viewModel.submit(word)
        }
        // 从详情/播放返回搜索页时恢复焦点到离开前的结果卡,并避免再次弹出键盘。
        var lastFocusedResultId by rememberSaveable { mutableStateOf<String?>(null) }
        var inputFocusedOnce by rememberSaveable { mutableStateOf(false) }
        // 已点击热词、但该关键词尚未完成(防抖中或请求中)且没有结果:显示
        // 加载态并让结果区承接焦点,防止键盘抢回焦点。
        val hotWordPending = focusResultsAfterHotWord &&
            state.query.trim().length >= 2 &&
            state.results.isEmpty() &&
            state.error == null &&
            state.completedQuery != state.query
        LaunchedEffect(hotWordPending, state.query, state.isSearching) {
            if (!hotWordPending) return@LaunchedEffect
            // 先让结果区拿到焦点,再等一帧隐藏 IME:输入框若在热词 chip
            // 移除的瞬间短暂拿回焦点,会立刻重新弹出键盘。
            runCatching { resultsFocus.requestFocus() }
            delay(120)
            keyboardController?.hide()
        }
        LaunchedEffect(state.isSearching, state.results, state.error, state.query, state.completedQuery) {
            if (!focusResultsAfterHotWord) return@LaunchedEffect
            when {
                state.results.isNotEmpty() -> {
                    focusResultsAfterHotWord = false
                    keyboardController?.hide()
                    runCatching { firstResultFocus.requestFocus() }
                }
                // 搜索已结束(成功但零结果/失败)或关键词被清空:释放 pending
                state.error != null || state.query.length < 2 ||
                    state.completedQuery == state.query -> {
                    focusResultsAfterHotWord = false
                    // 承接焦点的结果区容器随加载态一起失去可聚焦性:零结果时把焦点
                    // 交给空态动作按钮,否则焦点无处可落、遥控器按键像失灵了一样
                    // (失败态的 ErrorView 自己会聚焦重试按钮;未挂载时 requestFocus 吞掉)。
                    if (state.results.isEmpty()) runCatching { emptyActionFocus.requestFocus() }
                }
            }
        }
        LaunchedEffect(Unit) {
            // 只在首次进入搜索页时聚焦输入框;从详情返回时交给结果网格恢复焦点,
            // 否则键盘会重新弹出并遮住用户刚看完的结果列表。
            if (!inputFocusedOnce) {
                inputFocusedOnce = true
                searchFocus.requestFocus()
            }
        }
        OutlinedTextField(
            value = state.query,
            // 只更新文本，不搜索:TV 上边输入边搜会把每个按键都变成一次请求
            // (遥控器逐字输入往往十几键)，而且用户还没输完就看到半截结果。
            onValueChange = {
                focusResultsAfterHotWord = false
                viewModel.onQueryChange(it)
            },
            modifier = Modifier
                .fillMaxWidth()
                .requiredHeightIn(min = 64.dp)
                .focusRequester(searchFocus)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || event.key != Key.DirectionDown) {
                        return@onPreviewKeyEvent false
                    }
                    // 目标必须与下方结果区的渲染分支一一对应:骨架/加载态承接在
                    // 结果区容器上,空态动作只有"已提交且已完成"时才挂载。
                    // 已有旧结果时即便仍在搜索也落到首卡(结果容器只在骨架态承接)。
                    val target = when {
                        state.query.length < 2 -> firstHotFocus
                        state.results.isNotEmpty() -> firstResultFocus
                        state.isSearching || hotWordPending -> resultsFocus
                        state.error != null || state.completedQuery == state.query.trim() -> emptyActionFocus
                        else -> firstHotFocus
                    }
                    // 离开输入框即收起软键盘,把屏幕让给热词/结果/空态重试。
                    keyboardController?.hide()
                    // 目标节点可能尚未挂载(结果刚替换、热词行重建):requestFocus
                    // 对未挂载节点会抛 IllegalStateException,吞掉即可,不能崩溃。
                    runCatching { target.requestFocus() }
                    true
                },
            placeholder = {
                Text(
                    "搜索视频 / 片名 / 关键词",
                    color = TextTertiary,
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            textStyle = MaterialTheme.typography.titleLarge,
            singleLine = true,
            // 键盘"搜索"键是唯一的提交入口之一(与右侧搜索按钮等价)。
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = {
                    keyboardController?.hide()
                    // 短/空查询不发请求也不置 pending 标记:否则 hotWordPending
                    // 会因 completedQuery(null) != query("") 恒真,卡死加载骨架。
                    if (state.query.trim().length >= 2) {
                        focusResultsAfterHotWord = true
                    }
                    viewModel.submit(state.query)
                },
            ),
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (state.query.isNotEmpty()) {
                        TvIconButton(
                            onClick = {
                                viewModel.clear()
                                searchFocus.requestFocus()
                            },
                            contentDescription = "清除搜索",
                        ) {
                            Icon(Icons.Default.Close, contentDescription = null, tint = TextSecondary)
                        }
                    }
                    if (state.query.trim().length >= 2) {
                        TvIconButton(
                            onClick = {
                                keyboardController?.hide()
                                focusResultsAfterHotWord = true
                                viewModel.submit(state.query)
                            },
                            contentDescription = "搜索",
                        ) {
                            Icon(Icons.Default.Search, contentDescription = null, tint = AppleBlue)
                        }
                    }
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = AppleBlue,
                unfocusedBorderColor = DividerGray,
                cursorColor = AppleBlue,
                focusedTextColor = TextPrimary,
                unfocusedTextColor = TextPrimary,
            ),
        )
        Spacer(Modifier.height(12.dp))
        // 剩余高度交给结果区:网格/空态/加载态都在同一块可视区里排布,
        // 避免 fillMaxSize 抢整屏约束导致内容被顶出屏幕。
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .focusRequester(resultsFocus)
                .then(if (hotWordPending || state.isSearching) Modifier.focusable() else Modifier),
        ) {
        // 已有旧结果时保留列表(不闪骨架),但要有"搜索中"提示:弱网下新查询
        // 可能十几秒才返回,旧列表+无提示看起来像搜索没反应。
        if (state.isSearching && state.results.isNotEmpty()) {
            Text(
                text = "搜索中…",
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(top = 8.dp),
            )
        }
        when {
            // 搜索中:结果为空用骨架屏;已有旧结果时保留结果继续展示,
            // 避免每次新查询都把列表闪回转圈(弱网下尤其明显)。
            (state.isSearching && state.results.isEmpty()) || hotWordPending ->
                VideoGridSkeleton(modifier = Modifier.fillMaxSize(), horizontalContentPadding = 0.dp)
            state.error != null -> ErrorView(
                message = state.error!!,
                modifier = Modifier.fillMaxSize(),
                onRetry = {
                    keyboardController?.hide()
                    focusResultsAfterHotWord = true
                    viewModel.submit(state.query)
                },
                autoFocusRetry = true,
                retryFocusRequester = emptyActionFocus,
            )
            state.query.length < 2 -> SearchHints(
                header = "输入至少 2 个字符搜索视频",
                recent = state.history,
                hotKeywords = if (provider == "youtube") YOUTUBE_HOT_KEYWORDS else SEARCH_HOT_KEYWORDS,
                hotKeywordsTitle = "热门搜索 · ${providerDisplayName(provider)}",
                firstHotFocus = firstHotFocus,
                onWordClick = { submitKeyword(it) },
                onClearHistory = { viewModel.clearHistory() },
            )
            state.results.isNotEmpty() -> Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "搜索结果",
                        color = TextSecondary,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        buildString {
                            append("  ·  ")
                            if (state.total > state.results.size) {
                                append("已加载 ${state.results.size} / 共 ${state.total} 条")
                            } else {
                                append("${state.results.size} 条")
                            }
                            append(" · ${providerDisplayName(provider)}")
                        },
                        color = TextTertiary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                PagedVideoGrid(
                    items = state.results,
                    onItemClick = onVideoClick,
                    onLoadMore = viewModel::loadMore,
                    isLoadingMore = state.isLoadingMore,
                    loadMoreFailed = state.loadMoreFailed,
                    onRetryLoadMore = viewModel::retryLoadMore,
                    modifier = Modifier.weight(1f),
                    // 搜索页外层 Column 已统一留 48dp 横向安全边距,网格不再叠加。
                    horizontalContentPadding = 0.dp,
                    firstItemFocusRequester = firstResultFocus,
                    firstItemUpFocusRequester = searchFocus,
                    resetKey = state.query,
                    initialFocusItemId = lastFocusedResultId,
                    onItemFocused = { lastFocusedResultId = it },
                )
            }
            // 空态只在"已提交且已完成"时出现:输入中未提交的关键词不能提前宣判
            // "没有找到",否则用户每敲一个字都会看到一句否定结论。
            state.completedQuery == state.query.trim() -> EmptyStateView(
                message = "没有找到相关视频",
                detail = "换个关键词或视频源再试试",
                actionLabel = "清空搜索",
                onAction = {
                    viewModel.clear()
                    searchFocus.requestFocus()
                },
                actionFocusRequester = emptyActionFocus,
            )
            // 已输入 ≥2 字但未提交:继续展示热词/历史,并提示按搜索键开始。
            else -> SearchHints(
                header = "按搜索键开始搜索，或从下方选择一个关键词",
                recent = state.history,
                hotKeywords = if (provider == "youtube") YOUTUBE_HOT_KEYWORDS else SEARCH_HOT_KEYWORDS,
                hotKeywordsTitle = "热门搜索 · ${providerDisplayName(provider)}",
                firstHotFocus = firstHotFocus,
                onWordClick = { submitKeyword(it) },
                onClearHistory = { viewModel.clearHistory() },
            )
        }
        }
    }
}

/**
 * 空查询/未提交时的提示列:最近搜索 + 热门搜索。
 * 热词与历史都是 FlowRow 自动换行(按 6 个一组硬切 Row 在长词/大字体下会溢出屏幕);
 * 整列可滚动,历史条目多时底部热词不会被顶出可视区。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchHints(
    header: String,
    recent: List<String>,
    hotKeywords: List<String>,
    hotKeywordsTitle: String,
    firstHotFocus: FocusRequester,
    onWordClick: (String) -> Unit,
    onClearHistory: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Text(
            header,
            color = TextSecondary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(vertical = 20.dp),
        )
        // 最近搜索:优先展示本地历史,一键重搜(遥控器逐字输入成本高)。
        if (recent.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "最近搜索",
                    color = TextTertiary,
                    style = MaterialTheme.typography.bodySmall,
                )
                TvChip(
                    label = "清空历史",
                    selected = false,
                    onClick = onClearHistory,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                recent.forEachIndexed { index, word ->
                    TvChip(
                        label = word,
                        selected = false,
                        onClick = { onWordClick(word) },
                        // 有最近搜索时首焦点给最近搜索,热词不再抢焦点。
                        modifier = if (index == 0) Modifier.focusRequester(firstHotFocus) else Modifier,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        // 热门搜索词:一键点选,免去方向键逐字输入。
        Text(
            hotKeywordsTitle,
            color = TextTertiary,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            hotKeywords.forEachIndexed { index, word ->
                TvChip(
                    label = word,
                    selected = false,
                    onClick = { onWordClick(word) },
                    modifier = if (index == 0 && recent.isEmpty()) {
                        Modifier.focusRequester(firstHotFocus)
                    } else {
                        Modifier
                    },
                )
            }
        }
    }
}