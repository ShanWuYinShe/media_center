package com.example.mediacenter.ui.home

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.mediacenter.MainActivity
import com.example.mediacenter.data.VideoSummary
import com.example.mediacenter.ui.components.dp
import com.example.mediacenter.ui.components.elevationCompat
import com.example.mediacenter.ui.components.frameMatch
import com.example.mediacenter.ui.components.applyCardFocus
import com.example.mediacenter.ui.components.gridColumns
import com.example.mediacenter.ui.components.label
import com.example.mediacenter.ui.components.linearMatch
import com.example.mediacenter.ui.loadImage
import com.example.mediacenter.ui.setPlaceholderVisible
import com.example.mediacenter.ui.components.match
import com.example.mediacenter.ui.components.posterCardWidth
import com.example.mediacenter.ui.components.rounded
import com.example.mediacenter.ui.components.roundedGradient
import com.example.mediacenter.ui.components.roundedVisibleStroke
import com.example.mediacenter.ui.components.videoMeta
import com.example.mediacenter.ui.components.wrap
import com.example.mediacenter.ui.components.withStartMargin
import com.example.mediacenter.ui.config.ViewTypeFooter
import com.example.mediacenter.ui.homeCategoryKey
import com.example.mediacenter.ui.homeDefaultCategoryTarget
import com.example.mediacenter.ui.requestHomeFocus
import com.example.mediacenter.ui.showWatchHistoryManageDialog
import com.example.mediacenter.ui.config.FooterStableId
import com.example.mediacenter.ui.config.ViewTypeVideo
import com.example.mediacenter.ui.theme.Colors
import com.example.mediacenter.ui.theme.HomeFocusArea
import com.example.mediacenter.ui.theme.HomeFocusTarget
import com.example.mediacenter.ui.views.ThumbnailImageView
import com.example.mediacenter.ui.views.ChevronDownView

// RecyclerView 视图缓存大小:滚出屏幕的卡片先留缓存(不清 bitmap)快速滚回即显;
// 太大浪费内存(老盒子低堆),太小失去缓存意义。6 张 ≈ 2 行卡片。
private const val VIDEO_VIEW_CACHE_SIZE = 6

    internal fun MainActivity.videoGrid(
        items: List<VideoSummary>,
        canLoadMore: Boolean,
        loadingMore: Boolean,
        loadMoreError: String?,
        onRetryLoadMore: () -> Unit,
        focusTarget: HomeFocusTarget?,
        isContinue: Boolean = false,
    ): View {
        val columns = gridColumns()
        val cardWidth = posterCardWidth(columns)
        val cardHeight = (cardWidth * 10f / 16f).toInt()
        val adapter = VideoGridAdapter(
            activity = this,
            columns = columns,
            cardWidth = cardWidth,
            cardHeight = cardHeight,
            onRetryLoadMore = onRetryLoadMore,
            isContinue = isContinue,
        )
        val layoutManager = GridLayoutManager(this, columns).apply {
            isItemPrefetchEnabled = false
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return if (adapter.isFooterPosition(position)) columns else 1
                }
            }
        }
        val recycler = RecyclerView(this).apply {
            this.layoutManager = layoutManager
            this.adapter = adapter
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            isFocusable = false
            // clipToPadding=false 让首/末行聚焦放大有呼吸空间;clipChildren=true 把
            // 滚动出顶部的卡片裁掉,避免内容向上溢出盖住分类栏(分类栏是 LinearLayout
            // 中更靠前的兄弟,默认会被靠后的列表绘制覆盖)。顶部 padding 已留出聚焦
            // 放大所需的余量,首行 1.06x 放大不会被裁。
            clipToPadding = false
            clipChildren = true
            setPadding(0, dp(16), 0, dp(32))
            itemAnimator = null
            // 保留少量视图缓存:滚出屏幕的卡片先留在缓存里(不清 bitmap),
            // 快速滚回时立即显示,不用重新解码;超出的视图才走 onViewRecycled 释放
            // 资源。此前 0 缓存 + detach 即清图,快速滚动反复解码导致占位图闪烁。
            setItemViewCacheSize(VIDEO_VIEW_CACHE_SIZE)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val lastVisible = layoutManager.findLastVisibleItemPosition()
                    if (lastVisible >= adapter.videoCount - columns) {
                        // loadMore() 会同步把 loadingMore=true 推给 StateFlow,
                        // 触发 render()->setData()->notifyItemChanged()。若直接在滚动回调里
                        // 调用,会在 RecyclerView 滚动派发期间修改适配器而抛 IllegalStateException。
                        // post 到下一帧,等本次滚动/布局派发结束后再触发。
                        recyclerView.post { viewModel.loadMore() }
                    }
                }
            })
        }
        homeVideoRecycler = recycler
        homeVideoAdapter = adapter
        // 恢复之前保存的滚动位置(如从分类栏焦点返回、invalidateUi 后重建等)
        savedGridState?.let { state ->
            layoutManager.onRestoreInstanceState(state)
            savedGridState = null
        }
        adapter.setData(
            newItems = items,
            newCanLoadMore = canLoadMore,
            newLoadingMore = loadingMore,
            newLoadMoreError = loadMoreError,
            focusTarget = focusTarget,
        )
        if (focusTarget is HomeFocusTarget.Video) {
            adapter.indexOfVideo(focusTarget.id).takeIf { it >= 0 }?.let { index ->
                recycler.scrollToPosition(index)
            }
        }
        return recycler
    }

    internal fun MainActivity.loadMoreIndicator(loadingMore: Boolean): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(24), 0, dp(24), 0)
            background = rounded(Colors.GlassFill, 24, 1, Colors.GlassBorder)
        }
        if (loadingMore) {
            row.addView(
                ProgressBar(this).apply { contentDescription = "正在加载" },
                LinearLayout.LayoutParams(dp(22), dp(22)),
            )
            row.addView(label("正在加载更多…", 14f, Colors.TEXT_SECONDARY, bold = true, maxLines = 1), LinearLayout.LayoutParams(wrap(), wrap()).withStartMargin(dp(12)))
        } else {
            row.addView(ChevronDownView(this), LinearLayout.LayoutParams(dp(16), dp(16)))
            row.addView(label("继续浏览自动加载", 14f, Colors.TEXT_TERTIARY, maxLines = 1), LinearLayout.LayoutParams(wrap(), wrap()).withStartMargin(dp(8)))
        }
        return row
    }

    internal fun MainActivity.loadMoreErrorIndicator(message: String, onRetry: () -> Unit): View {
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
            // 最小高度 48dp：这是可聚焦行，太矮会让焦点指示几乎不可见
            minimumHeight = dp(48)
            setPadding(dp(24), dp(8), dp(24), dp(8))
            val normalBackground = rounded(Colors.GlassFill, 24, 1, Colors.GlassBorder)
            val focusedBackground = roundedVisibleStroke(Colors.GlassFillStrong, 24, 2f, Colors.APPLE_BLUE)
            background = normalBackground
            isFocusable = true
            isClickable = true
            setOnClickListener { onRetry() }
            // 整行宽度被 RecyclerView 裁切,不能做 1.06 放大(会切掉左右焦点框);
            // 用底色 + 2dp 蓝色描边表达焦点,保证"焦点在可见行上"。
            setOnFocusChangeListener { _, focused ->
                background = if (focused) focusedBackground else normalBackground
                elevationCompat(if (focused) dp(4).toFloat() else 0f)
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            }
            addView(label(message, 14f, Colors.TEXT_SECONDARY, bold = true, maxLines = 2), LinearLayout.LayoutParams(0, wrap(), 1f))
            addView(label("重试", 14f, Colors.APPLE_BLUE, bold = true, maxLines = 1), LinearLayout.LayoutParams(wrap(), wrap()).withStartMargin(dp(12)))
        }
    }

    internal class VideoGridAdapter(
        private val activity: MainActivity,
        private val columns: Int,
        private val cardWidth: Int,
        private val cardHeight: Int,
        private val onRetryLoadMore: () -> Unit,
        private val isContinue: Boolean = false,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<VideoSummary> = emptyList()
        private var canLoadMore: Boolean = false
        private var loadingMore: Boolean = false
        private var loadMoreError: String? = null
        private var pendingFocusTarget: HomeFocusTarget.Video? = null

        val videoCount: Int
            get() = items.size

        init {
            setHasStableIds(true)
        }

        fun setData(
            newItems: List<VideoSummary>,
            newCanLoadMore: Boolean,
            newLoadingMore: Boolean,
            newLoadMoreError: String?,
            focusTarget: HomeFocusTarget?,
        ) {
            val oldItems = items
            val oldCanLoadMore = canLoadMore
            val oldLoadingMore = loadingMore
            val oldLoadMoreError = loadMoreError
            if (focusTarget is HomeFocusTarget.Video) {
                pendingFocusTarget = focusTarget
            }

            items = newItems
            canLoadMore = newCanLoadMore
            loadingMore = newLoadingMore
            loadMoreError = newLoadMoreError

            val samePrefix = oldItems.size <= newItems.size &&
                oldItems.indices.all { index -> oldItems[index] == newItems[index] }
            if (!samePrefix) {
                val common = minOf(oldItems.size, newItems.size)
                if (common > 0) notifyItemRangeChanged(0, common)
                if (newItems.size > oldItems.size) {
                    notifyItemRangeInserted(common, newItems.size - common)
                } else if (oldItems.size > newItems.size) {
                    notifyItemRangeRemoved(common, oldItems.size - common)
                }
            } else {
                val insertedCount = newItems.size - oldItems.size
                if (insertedCount > 0) {
                    notifyItemRangeInserted(oldItems.size, insertedCount)
                }
            }
            // footer 通知必须无条件后置:此前非前缀分支直接 return,canLoadMore 同时翻转时
            // itemCount 变化与通知不匹配,RecyclerView 会抛 Inconsistency detected。
            // 视频列表通知执行后旧 footer 已被移动到新末尾(items.size),以下位置均按新列表算。
            when {
                oldCanLoadMore && newCanLoadMore -> {
                    val sizeChanged = oldItems.size != newItems.size
                    if (sizeChanged || oldLoadingMore != newLoadingMore || oldLoadMoreError != newLoadMoreError) {
                        notifyItemChanged(items.size)
                    }
                }
                oldCanLoadMore && !newCanLoadMore -> notifyItemRemoved(items.size)
                !oldCanLoadMore && newCanLoadMore -> notifyItemInserted(items.size)
            }
        }

        fun requestFocusOn(target: HomeFocusTarget.Video) {
            pendingFocusTarget = target
            val index = indexOfVideo(target.id)
            if (index >= 0) notifyItemChanged(index)
        }

        fun indexOfVideo(videoId: String): Int {
            return items.indexOfFirst { it.id == videoId }
        }

        fun isFooterPosition(position: Int): Boolean {
            return canLoadMore && position == items.size
        }

        override fun getItemCount(): Int {
            return items.size + if (canLoadMore) 1 else 0
        }

        override fun getItemId(position: Int): Long {
            return if (isFooterPosition(position)) {
                FooterStableId
            } else {
                stableVideoId(items[position].id)
            }
        }

        override fun getItemViewType(position: Int): Int {
            return if (isFooterPosition(position)) ViewTypeFooter else ViewTypeVideo
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == ViewTypeFooter) {
                LoadMoreHolder()
            } else {
                VideoHolder()
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is LoadMoreHolder) {
                holder.bind(loadingMore, loadMoreError)
            } else if (holder is VideoHolder) {
                holder.bind(items[position], position)
            }
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            super.onViewAttachedToWindow(holder)
            if (holder is VideoHolder) {
                holder.loadVisibleThumbnail()
            }
        }

        override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
            if (holder is VideoHolder) {
                // 只取消未完成的加载,不清 bitmap:视图还在 cache 里,保留位图
                // 让快速滚回立即显示;真正的资源释放在 onViewRecycled(缓存淘汰时)。
                holder.cancelPendingThumbnailLoad()
            }
            super.onViewDetachedFromWindow(holder)
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is VideoHolder) {
                holder.recycle()
            }
            super.onViewRecycled(holder)
        }

        private fun stableVideoId(value: String): Long {
            var result = 1125899906842597L
            value.forEach { char -> result = 31 * result + char.code }
            return result
        }

        private inner class VideoHolder : RecyclerView.ViewHolder(createVideoCardRoot()) {
            private val card: FrameLayout = itemView as FrameLayout
            private val imageWrap = FrameLayout(activity).apply {
                // 描边由上层 focusRing 统一绘制(图片会盖住 background 上的描边),
                // 这里只保留圆角渐变底板。
                background = activity.roundedGradient(
                    Colors.PlaceholderTop,
                    Colors.PlaceholderBottom,
                    16,
                )
            }
            private val image = ThumbnailImageView(activity).apply {
                // 卡片是 16dp 圆角,图片必须自己裁圆角,否则方角图会盖住圆角背景。
                cornerRadiusPx = activity.dp(16).toFloat()
            }
            private val initials = activity.label("", 42f, Colors.TEXT_TERTIARY, bold = true, maxLines = 1).apply {
                gravity = Gravity.CENTER
                alpha = 1f
            }
            private val title = activity.label("", 20f, Colors.TEXT_PRIMARY, bold = true, maxLines = 2).apply {
                gravity = Gravity.BOTTOM or Gravity.START
            }
            // 时长徽章:右上角黑底半透明胶囊(与 normal 的 VideoCard 同口径),15sp。
            private val meta = activity.label("", 15f, Colors.TEXT_PRIMARY, bold = true, maxLines = 1).apply {
                setPadding(activity.dp(8), activity.dp(3), activity.dp(8), activity.dp(3))
                background = activity.rounded(Color.argb(170, 0, 0, 0), 6)
            }
            private val focusIndicator = View(activity).apply {
                background = activity.rounded(Colors.APPLE_BLUE, 999)
                alpha = 0f
            }
            private val progressTrack = FrameLayout(activity).apply {
                background = activity.rounded(Color.argb(120, 0, 0, 0), 2)
                visibility = View.GONE
            }
            private val progressBar = View(activity).apply {
                background = activity.rounded(Colors.APPLE_BLUE, 2)
            }
            // 焦点描边必须画在缩略图之上:原来写在 imageWrap.background 上,被铺满的
            // 图片整幅盖住,卡片焦点框实际一个像素都看不见(只剩底部蓝条+缩放)。
            private val focusRing = View(activity).apply {
                background = activity.rounded(Color.TRANSPARENT, 16, 1, Colors.GlassBorder)
            }
            private var boundVideo: VideoSummary? = null
            private var boundThumbnailUrl: String? = null

            init {
                imageWrap.addView(image, activity.frameMatch())
                imageWrap.addView(initials, activity.frameMatch())
                imageWrap.addView(
                    View(activity).apply {
                        background = GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            intArrayOf(Color.argb(22, 255, 255, 255), Color.TRANSPARENT),
                        )
                    },
                    activity.frameMatch(),
                )
                imageWrap.addView(
                    View(activity).apply {
                        background = GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            intArrayOf(Color.TRANSPARENT, Color.argb(220, 0, 0, 0)),
                        )
                    },
                    activity.frameMatch(),
                )
                imageWrap.addView(
                    focusIndicator,
                    FrameLayout.LayoutParams(match(), activity.dp(4), Gravity.BOTTOM).apply {
                        leftMargin = activity.dp(12)
                        rightMargin = activity.dp(12)
                        bottomMargin = activity.dp(0)
                    },
                )
                // 时长徽章贴缩略图右上角(meta 为空时 bind 阶段 GONE)。
                imageWrap.addView(
                    meta,
                    FrameLayout.LayoutParams(wrap(), wrap(), Gravity.TOP or Gravity.END).apply {
                        topMargin = activity.dp(10)
                        rightMargin = activity.dp(10)
                    },
                )
                progressTrack.addView(progressBar, FrameLayout.LayoutParams(0, match(), Gravity.START))
                imageWrap.addView(
                    progressTrack,
                    FrameLayout.LayoutParams(match(), activity.dp(4), Gravity.BOTTOM).apply {
                        leftMargin = activity.dp(12)
                        rightMargin = activity.dp(12)
                        bottomMargin = activity.dp(6)
                    },
                )
                // 最后加的覆盖层:焦点描边在图片与文字之上,保证完整可见。
                imageWrap.addView(focusRing, activity.frameMatch())
                card.addView(imageWrap, activity.frameMatch())

                val textBlock = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.BOTTOM
                    setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(14))
                    addView(title, activity.linearMatch())
                }
                imageWrap.addView(textBlock, FrameLayout.LayoutParams(match(), wrap(), Gravity.BOTTOM))

                activity.applyCardFocus(card) { focused ->
                    imageWrap.background = activity.roundedGradient(
                        if (focused) Colors.SURFACE_FOCUSED else Colors.PlaceholderTop,
                        if (focused) Colors.SURFACE_FOCUSED else Colors.PlaceholderBottom,
                        16,
                    )
                    // 海报卡焦点描边 3dp(与 normal VideoCard 的 focusedBorder 3dp 同值,卡片比
                    // 按钮大一圈、3dp 在 10ft 下才可见);常态保留 1dp 玻璃描边。
                    focusRing.background = if (focused) {
                        activity.roundedVisibleStroke(
                            Color.TRANSPARENT,
                            16,
                            3f,
                            Colors.GLASS_BORDER_FOCUSED,
                        )
                    } else {
                        activity.rounded(Color.TRANSPARENT, 16, 1, Colors.GlassBorder)
                    }
                    imageWrap.elevationCompat(if (focused) activity.dp(14).toFloat() else 0f)
                    val video = boundVideo
                    if (focused && video != null) {
                        activity.homeFocusArea = HomeFocusArea.Video
                        activity.rememberedVideoFocusByCategory[activity.homeCategoryKey(activity.currentState)] = video.id
                    }
                    focusIndicator.animate().cancel()
                    focusIndicator.animate().alpha(if (focused) 1f else 0f).setDuration(140).start()
                }
            }

            fun bind(video: VideoSummary, index: Int) {
                boundVideo = video
                card.tag = HomeFocusTarget.Video(video.id).viewTag()
                title.text = video.title
                // 无时长信息时 meta 为空:直接隐藏行,不显示"公开视频"这类无意义占位文案
                meta.text = videoMeta(video)
                meta.visibility = if (meta.text.isBlank()) View.GONE else View.VISIBLE
                initials.text = video.title.take(2).ifBlank { "影" }
                boundThumbnailUrl = video.thumbnailUrl
                image.cancelThumbnailLoad()
                image.setThumbnailBitmap(null)
                setPlaceholderVisible(initials, true)
                if (card.isAttachedToWindow) {
                    loadVisibleThumbnail()
                }

                val watchEntry = activity.currentState.watchEntries.firstOrNull { it.videoId == video.id }
                if (watchEntry != null && watchEntry.durationSeconds > 0 && watchEntry.positionSeconds >= 30) {
                    val ratio = (watchEntry.positionSeconds.toFloat() / watchEntry.durationSeconds).coerceIn(0f, 1f)
                    progressTrack.visibility = View.VISIBLE
                    val trackW = (cardWidth - activity.dp(24))
                    val fillW = (trackW * ratio).toInt().coerceAtLeast(activity.dp(4))
                    progressBar.layoutParams = FrameLayout.LayoutParams(fillW, match(), Gravity.START)
                } else {
                    progressTrack.visibility = View.GONE
                }

                if (isContinue) {
                    card.setOnClickListener {
                        activity.cancelPendingCategorySelect()
                        val page = watchEntry?.page ?: 0
                        activity.viewModel.openDetails(video, autoPlay = true, page = page)
                    }
                    card.setOnLongClickListener {
                        activity.showWatchHistoryManageDialog(
                            video,
                            onRestart = {
                                activity.viewModel.restartWatchHistory(video.id) {
                                    activity.viewModel.openDetails(video, autoPlay = true, page = 0)
                                }
                            },
                            onRemove = { activity.viewModel.removeWatchHistory(video.id) },
                        )
                        true
                    }
                } else {
                    card.setOnClickListener {
                        activity.cancelPendingCategorySelect()
                        activity.viewModel.openDetails(video)
                    }
                    card.setOnLongClickListener(null)
                }
                card.setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    if (isContinue && (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_INFO)) {
                        activity.showWatchHistoryManageDialog(
                            video,
                            onRestart = {
                                activity.viewModel.restartWatchHistory(video.id) {
                                    activity.viewModel.openDetails(video, autoPlay = true, page = 0)
                                }
                            },
                            onRemove = { activity.viewModel.removeWatchHistory(video.id) },
                        )
                        return@setOnKeyListener true
                    }
                    // loadMore 追加后,bind 时捕获的 index/itemCount 会变陈旧,
                    // 用实时的 binding 位置和适配器数量判断边界,避免中部 item 被
                    // 误判为末项而挡住右移。
                    val pos = bindingAdapterPosition.takeIf { it >= 0 } ?: index
                    val count = videoCount
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (pos >= columns) return@setOnKeyListener false
                            if (activity.currentState.query.isNotBlank()) {
                                // 搜索结果首卡 UP 回面板顶栏「搜索」按钮:直接 requestFocus 到已存在的
                                // 视图(tag=home:search),不走 invalidateUi 整屏重建丢焦。
                                activity.homeFocusArea = HomeFocusArea.Search
                                activity.requestHomeFocus(HomeFocusTarget.Search)
                                true
                            } else {
                                // 分类浏览首行上移直接回当前分类标签。
                                activity.savedGridState = activity.homeVideoRecycler?.layoutManager?.onSaveInstanceState()
                                activity.homeDefaultCategoryTarget(activity.currentState)?.let { target ->
                                    activity.homeFocusArea = HomeFocusArea.Category
                                    activity.requestHomeFocus(target)
                                    true
                                } ?: false
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> pos % columns == 0
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            pos == count - 1 || pos % columns == columns - 1
                        }
                        else -> false
                    }
                }

                val target = pendingFocusTarget
                if (target != null && target.id == video.id) {
                    pendingFocusTarget = null
                    card.post {
                        // post 执行时本卡可能已被回收重绑(快速滚动/切类):先核对当前绑定仍是目标
                        // 视频且卡仍在窗内,否则把待恢复目标还回去等下一次 bind,绝不把焦点抢给错卡。
                        if (boundVideo?.id == target.id && card.isAttachedToWindow) {
                            if (card.requestFocus()) activity.pendingHomeFocus = null
                        } else if (pendingFocusTarget == null) {
                            pendingFocusTarget = target
                        }
                    }
                }
            }

            fun loadVisibleThumbnail() {
                val video = boundVideo ?: return
                activity.loadImage(
                    url = boundThumbnailUrl,
                    headers = emptyMap(),
                    image = image,
                    placeholder = initials,
                    title = video.title,
                    maxWidthPx = cardWidth,
                    maxHeightPx = cardHeight,
                )
            }

            /** 只取消未完成的加载,保留已解码位图(滚动优化:滚回立即显示)。 */
            fun cancelPendingThumbnailLoad() {
                image.cancelThumbnailLoad()
            }

            /** 完整释放:取消加载 + 清位图 + 显示占位(视图被回收/重绑时调用)。 */
            fun cancelVisibleThumbnail() {
                cancelPendingThumbnailLoad()
                image.setThumbnailBitmap(null)
                setPlaceholderVisible(initials, true)
            }

            fun recycle() {
                cancelVisibleThumbnail()
                boundVideo = null
                boundThumbnailUrl = null
            }
        }

        private inner class LoadMoreHolder : RecyclerView.ViewHolder(createLoadMoreRoot()) {
            private val container: FrameLayout = itemView as FrameLayout

            fun bind(loading: Boolean, error: String?) {
                container.removeAllViews()
                container.addView(
                    if (error == null) {
                        activity.loadMoreIndicator(loading)
                    } else {
                        activity.loadMoreErrorIndicator(error, onRetryLoadMore)
                    },
                    activity.frameMatch(),
                )
            }
        }

        private fun createVideoCardRoot(): FrameLayout {
            return FrameLayout(activity).apply {
                layoutParams = RecyclerView.LayoutParams(cardWidth, cardHeight).apply {
                    setMargins(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(18))
                }
                clipChildren = false
                isFocusable = true
                isClickable = true
                background = activity.rounded(Color.TRANSPARENT, 16, 1, Color.TRANSPARENT)
                setPadding(activity.dp(3), activity.dp(3), activity.dp(3), activity.dp(3))
            }
        }

        private fun createLoadMoreRoot(): FrameLayout {
            return FrameLayout(activity).apply {
                layoutParams = RecyclerView.LayoutParams(match(), activity.dp(72)).apply {
                    setMargins(0, activity.dp(4), 0, activity.dp(18))
                }
            }
        }
    }
