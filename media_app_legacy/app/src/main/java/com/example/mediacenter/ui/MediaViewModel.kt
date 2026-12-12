package com.example.mediacenter.ui

import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.mediacenter.data.ApiException
import com.example.mediacenter.data.BandwidthHistoryCore
import com.example.mediacenter.data.BandwidthStore
import com.example.mediacenter.data.ContentCategory
import com.example.mediacenter.data.HomeSnapshot
import com.example.mediacenter.data.MediaRepositoryApi
import com.example.mediacenter.data.PlaybackOption
import com.example.mediacenter.data.PlaybackPages
import com.example.mediacenter.data.PlaybackPositionStore
import com.example.mediacenter.data.PlaybackQuality
import com.example.mediacenter.data.PlaybackResult
import com.example.mediacenter.data.ProviderInfo
import com.example.mediacenter.data.SearchHistory
import com.example.mediacenter.data.SearchHistoryCore
import com.example.mediacenter.data.parsePageId
import com.example.mediacenter.data.playbackStorageKey
import com.example.mediacenter.data.VideoCollectionResponse
import com.example.mediacenter.data.VideoDetails
import com.example.mediacenter.MediaCenterApp
import com.example.mediacenter.data.VideoSummary
import com.example.mediacenter.data.WatchEntry
import com.example.mediacenter.data.WatchHistory
import com.example.mediacenter.log.AppLog
import com.example.mediacenter.player.LegacyPlaybackMediaCache
import com.example.mediacenter.ui.theme.HomeContinueTabId
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class MediaUiState(
    val query: String = "",
    val providers: List<ProviderInfo> = emptyList(),
    val currentProvider: String = "bilibili",
    val categories: List<ContentCategory> = emptyList(),
    // 不再硬编码具体 ID(服务端分类列表会演进,旧 ID 例如 "documentaries"
    // 会导致 404)。初始为 null,等 categories 拉到后由 loadCategoriesAndSearch
    // 自动取列表首项作为默认分类。
    val selectedCategoryId: String? = null,
    val items: List<VideoSummary> = emptyList(),
    val watchEntries: List<WatchEntry> = emptyList(),
    val selected: VideoDetails? = null,
    val playing: PlaybackOption? = null,
    val loading: Boolean = false,
    // 只有"播放失败自动恢复(recoverPlayback)"为 true:UI 据此只在恢复流程显示
    // "正在重试…"遮罩。切集/切清晰度/切页也是 loading,但文案应是"正在加载/切换",
    // 旧实现把两者混在一起,用户误以为播放失败在重试。
    val recoveringPlayback: Boolean = false,
    // 只有"播放页切清晰度"为 true:播放页据此显示「正在切换清晰度…」提示。
    // 切集/切分页/解析同样是 loading,但不该套用清晰度文案。
    val switchingQuality: Boolean = false,
    val loadingMore: Boolean = false,
    val loadMoreError: String? = null,
    val canLoadMore: Boolean = false,
    val page: Int = 0,
    val playingVideo: VideoSummary? = null,
    val error: String? = null,
    // 加载失败后正处于"自动重试"退避期:UI 显示失败原因 + 自动重试中,
    // 不再只给一个手动"重试"按钮(老盒子上网络抖动频繁,应自动恢复)。
    val autoRetrying: Boolean = false,
    // 多P视频的分页信息(当前页/总页数/页标题),UI 据此显示选集按钮。
    val currentPages: PlaybackPages? = null,
    // 当前视频全部可用清晰度(播放页清晰度切换弹窗数据源)。
    val availableQualities: List<PlaybackQuality> = emptyList(),
    // 服务端总条数(首页分类标题「共 N 部」);0 = 未知,UI 回退到已加载条数。
    val total: Int = 0,
    // 搜索面板「最近搜索」:IO 读取后写入,渲染层只读。
    val searchHistory: List<String> = emptyList(),
    // 详情页续播信息(断点/上次分页):IO 读取后写入,渲染层只读;按 videoId 校验归属。
    val resumeInfo: ResumeInfo? = null,
    // 播放页错误是否为「切换清晰度失败」:遮罩标题与「重试」动作据此区分(重切目标 qn)。
    val errorIsQualitySwitch: Boolean = false,
    val failedQualityQn: Int = 0,
)

/** 详情页续播信息:上次观看的分页 + 该页可恢复的断点位置(0 表示无断点)。 */
data class ResumeInfo(
    val videoId: String,
    val page: Int,
    val lastWatchedPage: Int,
    val positionMs: Long,
)

/**
 * 项目级"取消友好"的 runCatching:遇到 [CancellationException] **重抛**,
 * 让 coroutine 取消信号继续向上传播;其他异常打包为 [Result.failure]。
 *
 * 为什么需要:Kotlin 的 [runCatching] 会**吞掉** [CancellationException],
 * 导致旧 job 被 `cancel()` 后仍走 `onFailure` 把"搜索失败"写进 state,
 * 把新 job 刚刚写入的 `loading=true, error=null` 覆盖掉。
 *
 * 用法与 [runCatching] 完全一致,只是更安全。
 */
internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
}

// 单次播放会话内,自动从短期 URL 失效或瞬时 5xx(典型 502 Bad Gateway)
// 恢复的次数上限。
// 超过后不再自动重试,转为向用户展示错误并退回详情页,避免死循环。
private const val MaxPlaybackRecoveryAttempts = 3

// 起播自适应的档位上限:沿用「不超过 720P」的既有约定,避免一上来就 4K 压链路;
// 播放中带宽足够时仍可自动升到更高档(见 onBandwidthSample)。
private const val AdaptiveInitialMaxQn = 720
// 自动升降档的最小间隔:一次切档要重建播放器,过密会让人感觉一直在抖。
private const val AutoSwitchCooldownMs = 20_000L
// 升档前要求的最小缓冲:低于这个值时切档转圈最容易被看到。
private const val AutoSwitchMinBufferedMs = 4_000L

// 自动恢复的退避步长:第 n 次重试前等待 n * 该值,给 asset 代理回源(懒解析上游)
// warmup 时间。3 次重试合计约 1.5s + 3s + 4.5s = 9s,避免对仍在预热的网关连发请求。
private const val PlaybackRecoveryBackoffStepMs = 1_500L

// 判定“播放已稳定”的持续时长:只有同一播放地址连续顺畅播放超过该时长,才把
// [playbackRecoveryAttempts] 清零、重新积攒恢复额度。仅凭 STATE_READY 就清零会导致
// “就绪→播放数秒→再次失败”的流(典型:上游分段 403 / 签名中途过期)每轮都把计数器
// 复位,使 [MaxPlaybackRecoveryAttempts] 上限永远失效,陷入“刷新地址→重建播放器”的
// 无限恢复循环,持续吃内存/CPU/网络直至进程被杀、重启回首页。

class MediaViewModel(
    private val repository: MediaRepositoryApi,
    appContext: android.content.Context? = null,
) : ViewModel() {
    // 带宽估计跨会话记忆:起播时还没有实时带宽,用上次播放的估计选初始档位。
    private val bandwidthStore = appContext?.let { BandwidthStore(it.applicationContext) }
    private var estimateKbps: Long = bandwidthStore?.load() ?: 0L
    // 用户手动选过清晰度后,本次播放不再自动升/降档(避免和用户抢)。
    private var autoQualitySuspended = false
    private var lastAutoSwitchAtMs = 0L
    private val mutableState = MutableStateFlow(MediaUiState(currentProvider = repository.currentProvider))
    val state: StateFlow<MediaUiState> = mutableState

    // HTTPS 握手失败后是否已降级到明文 HTTP(供诊断弹窗显示)。
    val httpFallbackActive: Boolean
        get() = repository.httpFallbackActive
    private var searchJob: Job? = null
    private var loadMoreJob: Job? = null
    private var detailsJob: Job? = null
    private var recoveryJob: Job? = null
    private var playbackPrefetchJob: Job? = null
    // 详情页续播信息读取 job:切视频/切页时取消上一次,避免迟到回写。
    private var resumeInfoJob: Job? = null
    // 首页分类加载(loadCategoriesAndSearch)专用 job:失败自动重试期间可被
    // 用户手动 retry 安全替换,不会出现两个重试循环并存。
    private var loadHomeJob: Job? = null
    // 播放地址预取缓存:列表可见视频在后台提前解析,用户点详情时直接可用。
    // LRU 有上限:长时间浏览多个分类后纯 Java 对象持续累积,低堆老盒子有 OOM 风险
    // (插入顺序 LinkedHashMap,超限淘汰最早插入的条目)。
    // 条目带拉取时间戳:直链签名有时效,超过 PlaybackCacheTtlMs(5 分钟,与新版
    // PlaybackPrefetcher 同口径)不再复用,避免把过期 URL 原样还给播放器反复失败。
    private data class PlaybackCacheEntry(val result: PlaybackResult, val fetchedAtMs: Long)

    private val playbackCache = object : LinkedHashMap<String, PlaybackCacheEntry>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlaybackCacheEntry>?): Boolean =
            size > MaxPlaybackCacheEntries
    }

    /** 取未过期的预取结果;过期条目就地清除(含去重集,允许后续重新预取),返回 null。 */
    private fun freshCachedPlayback(videoId: String): PlaybackResult? {
        val entry = playbackCache[videoId] ?: return null
        if (System.currentTimeMillis() - entry.fetchedAtMs > PlaybackCacheTtlMs) {
            playbackCache.remove(videoId)
            prefetchedPlaybackIds.remove(videoId)
            return null
        }
        return entry.result
    }

    private fun putCachedPlayback(videoId: String, result: PlaybackResult) {
        playbackCache[videoId] = PlaybackCacheEntry(result, System.currentTimeMillis())
    }

    /** 解析失败/手动重试时清掉该视频的预取条目,避免反复拿到同一批失效直链。 */
    private fun invalidateCachedPlayback(videoId: String) {
        playbackCache.remove(videoId)
        prefetchedPlaybackIds.remove(videoId)
    }

    // 合集队列(服务端已过滤为 approved 剧集,顺序即连播顺序):起播时拉取并缓存,
    // playNext/playPrevious 优先按它推进,拉不到/不在队列里回落列表顺序。与新版
    // PlayerViewModel.loadCollection + PlaybackCollection 同语义的最小实现。
    private var collectionJob: Job? = null
    private var collectionItems: List<VideoSummary> = emptyList()
    private var collectionCurrentIndex: Int = -1

    /** 当前视频在合集队列中的下标(bvid 按 base 比对,兼容 bvid_pN 目录条);不在队列里返回 -1。 */
    private fun collectionIndexOf(videoId: String): Int {
        if (collectionItems.isEmpty()) return -1
        val base = collectionBaseId(videoId)
        val stored = collectionCurrentIndex
        if (stored in collectionItems.indices && collectionBaseId(collectionItems[stored].id) == base) {
            return stored
        }
        return collectionItems.indexOfFirst { collectionBaseId(it.id) == base }
    }

    private fun collectionBaseId(videoId: String): String =
        if (repository.currentProvider == "bilibili") parsePageId(videoId).first else videoId

    /**
     * 并行拉取当前视频的合集队列(失败静默:队列保持原样,续播回落列表顺序)。
     * 快速连播/切集时取消上一轮的请求,迟到响应按请求视频 id 校验后丢弃。
     */
    private fun loadCollectionFor(videoId: String) {
        collectionJob?.cancel()
        collectionJob = viewModelScope.launch {
            try {
                val response = repository.collectionFor(collectionBaseId(videoId))
                val currentId = mutableState.value.playingVideo?.id ?: mutableState.value.selected?.id
                if (currentId == null || collectionBaseId(currentId) != collectionBaseId(videoId)) {
                    return@launch
                }
                val items = response.items.orEmpty()
                if (response.collection == null || items.isEmpty()) {
                    collectionItems = emptyList()
                    collectionCurrentIndex = -1
                    return@launch
                }
                collectionItems = items
                collectionCurrentIndex =
                    response.currentIndex.takeIf { it in items.indices } ?: collectionIndexOf(videoId)
                AppLog.i("Playback", "collection loaded: ${response.collection.title} (${items.size} episodes)")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.w("Playback", "load collection failed: ${error.message}", error)
            }
        }
    }
    // 已预取 id 集合(去重用),同样设上限:超限后旧 id 被淘汰,
    // 对应视频滚动回可视区时会重新预取(可接受)。
    private val prefetchedPlaybackIds = LinkedHashSet<String>()
    // 在列表末尾按"下一个"时,记录续播来源 id:loadMore 拉到新一页后,
    // 在其 onSuccess 里自动续播该来源的下一条,避免自动续播在分页边界"断档"。
    private var pendingAutoAdvanceFromId: String? = null
    // 播放发生短期 URL 失效或瞬时 5xx(典型 502 Bad Gateway)时,自动刷新
    // 地址 / 切换到下一清晰度重试,而不是直接把用户弹回详情页。计数器在新播放开始
    // 或播放“持续稳定”一段时间后清零(见 [playbackSustained]),封顶
    // [MaxPlaybackRecoveryAttempts] 次后转为展示错误。注意:不能仅凭 STATE_READY
    // 就清零,否则“就绪即失败”的流会绕过上限陷入无限恢复循环。
    private var playbackRecoveryAttempts = 0
    private var playbackSession = 0L
    // 当前实际播放流的清晰度 qn(与 state.playing?.qn 同步):详情页 play() 与自动恢复
    // recoverPlayback 据此判断是否需要重新解析;播放页切档的「同档早退」不读本字段,
    // 直接对比实际播放流(见 switchQuality),避免经 ↓ 切视频/切页/自动恢复后陈旧值误判。
    private var currentPlaybackQn: Int = 0

    // 分类级内存缓存:再次进入已加载过的分类时,立即展示缓存内容,不再清空列表、
    // 不再 loading 转圈阻塞。仅当缓存过期(超过 [CategoryCacheTtlMs])时在后台静默刷新,
    // 且刷新只更新缓存、不改动当前可见列表/焦点,保证异步加载永不把用户弹离当前页面。
    private data class CategoryCacheEntry(
        val items: List<VideoSummary>,
        val page: Int,
        val canLoadMore: Boolean,
        val timestamp: Long,
    )

    // 分类级缓存 LRU 上限:超过后淘汰最早进入的分类,防止长会话内存无上限增长。
    private val categoryListCache = object : LinkedHashMap<String, CategoryCacheEntry>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CategoryCacheEntry>?): Boolean =
            size > MaxCategoryCacheEntries
    }
    private var categoryRefreshJob: Job? = null

    // 相邻分类预热:老盒子切 chip 后也要等目录请求,提前拉好邻居分类第一页,
    // 切过去直接命中 categoryListCache。只预热目录型 provider(bilibili),
    // youtube 分类是实时 ytsearch 不预热;每个分类只发一次,失败静默。
    private var categoryPrefetchJob: Job? = null
    private val categoryPrefetchInFlight = LinkedHashMap<String, Job>()
    // 用户最近一次点选的目标分类:join 预热任务后据此判断是否已被新选择替换。
    private var pendingCategoryId: String? = null

    private fun cacheCategoryList(
        categoryId: String,
        items: List<VideoSummary>,
        page: Int,
        canLoadMore: Boolean,
    ) {
        if (items.isEmpty()) return
        categoryListCache[categoryId] =
            CategoryCacheEntry(items, page, canLoadMore, System.currentTimeMillis())
    }

    // 预取列表可见视频的播放地址:浏览时后台提前解析 B 站 API,
    // 用户点详情时直接可用,无需网络等待。按视频 id 去重避免重复请求。
    //
    // 限制:只预取前 [MAX_PREFETCH] 条(用户不会逐一点开全部可见项),并发用信号量
    // 限到 [PREFETCH_CONCURRENCY](每条 playbackOptions 是 3 个串行网络调用,无限制并发
    // 会在长列表上打满网络/内存)。
    private fun prefetchVisiblePlayback(videos: List<VideoSummary>) {
        // YouTube 实时通道的解析是服务端 yt-dlp 重操作(解析槽位有限):
        // 浏览分类时预取会替用户触发最多 4 次解析,既可能占满服务端解析槽
        // (用户真正点播时反而 503),也抬高上游风控风险。仅目录型 provider
        // (B 站本地解析)做列表预取。
        if (repository.currentProvider == "youtube") return
        playbackPrefetchJob?.cancel()
        val candidates = videos
            .asSequence()
            .distinctBy { it.id }
            .filter { it.id !in prefetchedPlaybackIds }
            .take(MAX_PREFETCH)
            .toList()
        if (candidates.isEmpty()) return
        playbackPrefetchJob = viewModelScope.launch {
            val sem = Semaphore(PREFETCH_CONCURRENCY)
            coroutineScope {
                candidates.mapIndexed { index, video ->
                    launch {
                        if (video.id in prefetchedPlaybackIds) return@launch
                        val details = VideoDetails(
                            id = video.id, title = video.title,
                            description = video.description,
                            thumbnailUrl = video.thumbnailUrl,
                            thumbnailUrlLarge = video.thumbnailUrlLarge ?: video.thumbnailUrl,
                            durationSeconds = video.durationSeconds,
                        )
                        sem.withPermit {
                            runCatchingCancellable { repository.playbackOptions(details) }
                                .onSuccess { result ->
                                    putCachedPlayback(video.id, result)
                                    prefetchedPlaybackIds.add(video.id)
                                    // 预取 id 集上限:淘汰最早记录,避免无限膨胀
                                    while (prefetchedPlaybackIds.size > MaxPrefetchedIds) {
                                        prefetchedPlaybackIds.remove(prefetchedPlaybackIds.iterator().next())
                                    }
                                    // 解析成功顺手预热首段媒体缓存(头部/尾部)。只对列表第一条做:
                                    // 预取越靠后的视频越可能不被点开,每多一条多 2.8MB 流量。
                                    if (index == 0) {
                                        result.options.firstOrNull()?.let { option ->
                                            MediaCenterApp.instance?.let { context ->
                                                LegacyPlaybackMediaCache.prefetchInitialBytes(
                                                    context,
                                                    option.url,
                                                    option.mimeType,
                                                    hasAudioTrack = !option.audioUrl.isNullOrBlank(),
                                                )
                                            }
                                        }
                                    }
                                }
                        }
                    }
                }.joinAll()
            }
        }
    }
    init {
        // 凭证单独在后台拉取:不再阻塞首页 bootstrap(旧实现 await 凭证,
        // 弱网下首屏会被凭证接口的 15s×3 重试拖到半分钟以上)。
        viewModelScope.launch { repository.refreshCredentials() }
        refreshWatchHistory()
        refreshSearchHistory()
        viewModelScope.launch {
            // 冷启动 SWR:先用上次首屏快照渲染,再后台静默刷新;快照不可用则走原流程。
            val restored = restoreHomeSnapshot()
            loadCategoriesAndSearch(initialSilent = restored)
        }
    }

    /**
     * 读取首页首屏快照并渲染(SWR)。只在 provider 一致、快照非空时采用;
     * 读文件失败/过期/损坏都静默忽略,不影响原有启动流程。
     */
    private suspend fun restoreHomeSnapshot(): Boolean {
        // Loaded.snapshot 是要展示的快照;stale 时同样展示,后面的静默刷新会保证最终一致(SWR)。
        val snapshot = runCatchingCancellable {
            withContext(Dispatchers.IO) { repository.loadHomeSnapshot() }
        }.getOrNull()?.snapshot ?: return false
        if (snapshot.provider != repository.currentProvider ||
            snapshot.categories.isEmpty() ||
            snapshot.items.isEmpty()
        ) {
            return false
        }
        val categoryId = snapshot.selectedCategoryId
            .takeIf { id -> snapshot.categories.any { it.id == id } }
            ?: snapshot.categories.first().id
        mutableState.update { state ->
            if (state.items.isNotEmpty()) {
                state
            } else {
                state.copy(
                    categories = snapshot.categories,
                    selectedCategoryId = categoryId,
                    items = snapshot.items,
                    page = snapshot.page,
                    canLoadMore = snapshot.canLoadMore,
                    loading = false,
                    error = null,
                )
            }
        }
        AppLog.i(
            "Home",
            "restored home snapshot: provider=${snapshot.provider}, " +
                "category=$categoryId, ${snapshot.items.size} items",
        )
        return true
    }

    /**
     * 关闭搜索面板(BACK /「取消」)且面板里已是搜索结果时:清空关键词并恢复当前分类浏览。
     *
     * 首页本身不再承载搜索结果(结果只在搜索面板内渲染),因此关闭面板必须显式清 query
     * 并把 items 换回分类内容;优先复用分类缓存避免重新请求。
     */
    fun closeSearch() {
        val current = mutableState.value
        val categoryId = current.selectedCategoryId
        searchJob?.cancel()
        detailsJob?.cancel()
        recoveryJob?.cancel()
        loadMoreJob?.cancel()
        if (categoryId == null) {
            mutableState.update {
                it.copy(query = "", loading = false, error = null, selected = null, playing = null)
            }
            return
        }
        if (categoryId == HomeContinueTabId) {
            // 先清掉面板里的搜索命中并进入 loading,再在 IO 读完观看历史落 items;旧实现保留旧 items,
            // 面板关闭到历史读完成之间首页会闪一帧搜索结果。
            mutableState.update {
                it.copy(query = "", items = emptyList(), loading = true, error = null)
            }
            loadContinueTab()
            return
        }
        pendingCategoryId = categoryId
        val cached = categoryListCache[categoryId]
        if (cached != null && cached.items.isNotEmpty()) {
            applyCachedCategory(categoryId, cached)
            if (System.currentTimeMillis() - cached.timestamp > CategoryCacheTtlMs) {
                refreshCategoryInBackground(categoryId)
            }
        } else {
            // 先清空关键词与旧搜索结果,避免新分类内容到达前仍显示搜索命中。
            mutableState.update {
                it.copy(
                    query = "",
                    selectedCategoryId = categoryId,
                    total = 0,
                    loading = true,
                    error = null,
                    items = emptyList(),
                    page = 1,
                    canLoadMore = false,
                    loadingMore = false,
                    loadMoreError = null,
                )
            }
            search("", categoryId = categoryId)
        }
    }

    /** 搜索面板「最近搜索」:IO 读取后写入 state,渲染层只读。 */
    private fun refreshSearchHistory() {
        val context = MediaCenterApp.instance ?: return
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) { SearchHistory.entries(context) }
            mutableState.update { it.copy(searchHistory = entries) }
        }
    }

    /** 记录一次搜索关键词(SP/JSON 写入放 IO 线程),并刷新「最近搜索」。 */
    private fun recordSearchHistory(query: String) {
        val context = MediaCenterApp.instance ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { SearchHistory.record(context, query) }
            mutableState.update { it.copy(searchHistory = SearchHistoryCore.upsert(it.searchHistory, query)) }
        }
    }

    /** 设置页「清除搜索历史」:IO 清空后刷新 state。 */
    fun clearSearchHistory() {
        val context = MediaCenterApp.instance ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { SearchHistory.clear(context) }
            mutableState.update { it.copy(searchHistory = emptyList()) }
        }
    }

    /**
     * 「继续观看」数据来自本地观看历史(SP/JSON 读取放 IO 线程),读取完成后再落到 state。
     */
    private fun loadContinueTab() {
        val context = MediaCenterApp.instance ?: return
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) { WatchHistory.entries(context) }
            mutableState.update { state ->
                if (state.selectedCategoryId != HomeContinueTabId) {
                    state.copy(watchEntries = entries)
                } else {
                    state.copy(
                        query = "",
                        selectedCategoryId = HomeContinueTabId,
                        items = continueItems(entries, state.currentProvider),
                        watchEntries = entries,
                        total = 0,
                        page = 1,
                        canLoadMore = false,
                        loading = false,
                        loadingMore = false,
                        loadMoreError = null,
                        error = null,
                    )
                }
            }
        }
    }

    private fun continueItems(entries: List<WatchEntry>, provider: String): List<VideoSummary> =
        entries
            .filter { it.provider == provider && it.positionSeconds >= 30 }
            .map { entry ->
                val summary = entry.toVideoSummary()
                if (entry.page > 0) {
                    summary.copy(title = "第 ${entry.page + 1} 集 · ${summary.title}")
                } else {
                    summary
                }
            }

    /**
     * 播放页登记观看记录(WatchHistory.upsert 是 SP/JSON 写入,放 IO 线程)。
     */
    fun trackWatchProgress(entry: WatchEntry) {
        val context = MediaCenterApp.instance ?: return
        viewModelScope.launch(Dispatchers.IO) { WatchHistory.upsert(context, entry) }
    }

    /**
     * 详情页续播信息(上次分页 + 该页断点):SP/JSON 读取放 IO 线程后写入 state,
     * renderDetails 只读 state。多P视频上次看到的分页在范围内时,断点按该页读取。
     */
    fun refreshResumeInfo() {
        val current = mutableState.value
        val details = current.selected ?: return
        val context = MediaCenterApp.instance ?: return
        val pages = current.currentPages
        val totalPages = pages?.totalPages ?: 0
        val currentPage = pages?.currentPage ?: 0
        resumeInfoJob?.cancel()
        resumeInfoJob = viewModelScope.launch {
            val info = withContext(Dispatchers.IO) {
                val lastWatched = WatchHistory.pageOf(context, details.id)
                val targetPage = if (totalPages > 1 && currentPage == 0 && lastWatched > 0 && lastWatched < totalPages) {
                    lastWatched
                } else {
                    currentPage
                }
                // 断点「距结尾不足 15s 视为看完」必须按**目标页**时长判定:多P视频上次看到第 N 页时,
                // 用首页时长去比第 N 页的位置会误判为看完/没看完。优先取目标页时长,取不到再回退
                // 详情总时长(单P或分页时长缺失)。
                val pageDurationSeconds = pages?.pageDurations?.getOrNull(targetPage)
                    ?: details.durationSeconds ?: 0L
                ResumeInfo(
                    videoId = details.id,
                    page = targetPage,
                    lastWatchedPage = lastWatched,
                    // 传入时长让「距结尾不足 15s 视为看完」生效,看完的视频不再从片尾续播
                    positionMs = PlaybackPositionStore.resumePosition(
                        context,
                        playbackStorageKey(details.id, targetPage),
                        pageDurationSeconds * 1000L,
                    ),
                )
            }
            mutableState.update { state ->
                if (state.selected?.id != info.videoId) state else state.copy(resumeInfo = info)
            }
        }
    }

    fun search(
        query: String,
        // 空关键词 = 分类浏览,按 categoryId 拉分类视频;关键词搜索按 provider 分发
        // (bilibili/youtube 走服务端实时通道,其余走 /search),不再依赖 categoryId。
        categoryId: String? = mutableState.value.selectedCategoryId,
        // 冷启动快照已渲染时以静默方式刷新:不闪加载态、失败保留快照内容。
        silent: Boolean = false,
        // 首屏总预算截止时刻(仅 loadCategoriesAndSearch 的首次调用传入):
        // 分类阶段用掉一部分后,首屏视频请求只剩剩余预算,到点落错误态停手。
        deadlineAtMs: Long? = null,
    ) {
        val startedAtMs = System.currentTimeMillis()
        val current = mutableState.value
        val silentRefresh = silent || current.isContentScreen
        if (silentRefresh &&
            (query != current.query || categoryId != current.selectedCategoryId)
        ) {
            AppLog.i(
                "Search",
                "ignore offscreen search while content is visible: " +
                    "queryChanged=${query != current.query} categoryChanged=${categoryId != current.selectedCategoryId}",
            )
            return
        }
        if (query.isNotBlank()) {
            recordSearchHistory(query)
        }
        if (query.isBlank() && categoryId == HomeContinueTabId) {
            // 「继续观看」读本地观看历史(IO),读取完成后再落 state。
            mutableState.update {
                it.copy(
                    query = "",
                    selectedCategoryId = HomeContinueTabId,
                    total = 0,
                    loading = it.selectedCategoryId != HomeContinueTabId,
                    error = null,
                )
            }
            loadContinueTab()
            return
        }
        // 防御:服务端要求 q / category 至少一个,空 + null 直接拒绝避免反复 400。
        val effectiveCategoryId = if (categoryId == HomeContinueTabId) null else categoryId
        if (query.isBlank() && effectiveCategoryId == null) {
            if (!silentRefresh) {
                mutableState.update {
                    it.copy(loading = false, error = "请选择一个分类或输入关键词")
                }
            } else {
                AppLog.w("Search", "ignore invalid silent refresh while content is visible")
            }
            return
        }
        if (!silentRefresh) {
            detailsJob?.cancel()
            recoveryJob?.cancel()
            loadMoreJob?.cancel()
            pendingAutoAdvanceFromId = null
        }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            // 失败自动重试:非静默场景下,IO/瞬时错误最多重试
            // MAX_SEARCH_AUTO_RETRIES 次(退避见 SEARCH_AUTO_RETRY_BACKOFF_MS),
            // 退避期 UI 显示"自动重试中";重试期间用户切走(进入详情/播放页)
            // 则放弃重试,把错误静默丢弃,不覆盖新页面的状态。
            var attempt = 0
            while (true) {
                val isSilent = silent || mutableState.value.isContentScreen
                // 首屏总预算到点:不再发起/重试请求,直接落"加载超时"(静默刷新时保留快照原地不动)。
                if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) {
                    if (!isSilent) {
                        mutableState.update { state ->
                            if (state.isContentScreen) state
                            else state.copy(loading = false, autoRetrying = false, error = "加载超时，请检查网络后重试")
                        }
                    }
                    return@launch
                }
                mutableState.update {
                    if (isSilent || it.isContentScreen) {
                        it.copy(loadMoreError = null)
                    } else {
                        it.copy(
                            query = query,
                            selectedCategoryId = categoryId,
                            items = emptyList(),
                            total = 0,
                            loading = true,
                            loadingMore = false,
                            loadMoreError = null,
                            canLoadMore = false,
                            page = 1,
                            error = null,
                            autoRetrying = false,
                            selected = null,
                            playing = null,
                            playingVideo = null,
                            // 切换分类/新搜索后旧视频的选集与清晰度不再有效,
                            // 否则下一次进详情页会在解析完成前显示上一个视频的数据。
                            currentPages = null,
                            availableQualities = emptyList(),
                        )
                    }
                }
                runCatchingCancellable {
                    // 首屏总预算:到点由 withTimeoutOrNull 取消在飞请求(MediaApi 的
                    // OkHttp Call 会被 invokeOnCancellation 取消),不再被其内部
                    // 3 次重试拖出预算;超时按普通 IOException 走下面的失败分支。
                    if (deadlineAtMs == null) {
                        repository.search(query, effectiveCategoryId, page = 1, pageSize = PageSize)
                    } else {
                        val remainingMs = deadlineAtMs - System.currentTimeMillis()
                        withTimeoutOrNull(remainingMs.coerceAtLeast(1L)) {
                            repository.search(query, effectiveCategoryId, page = 1, pageSize = PageSize)
                        } ?: throw IOException("加载超时，请检查网络后重试")
                    }
                }
                    .onSuccess { response ->
                        // 关键词搜索一般不分页;例外是 bilibili 全站实时搜索(服务端按页代理
                        // B 站官方接口)与其余 provider 的目录搜索(服务端分页),与分类浏览一样可以续页;
                        // youtube 实时搜索是一次性聚合,不续页。
                        val canLoadMoreFirstPage = repository.currentProvider != "youtube" &&
                            response.items.size >= PageSize
                        mutableState.update { state ->
                            state.copy(
                                items = response.items,
                                total = response.total,
                                loading = if (isSilent || state.isContentScreen) state.loading else false,
                                canLoadMore = canLoadMoreFirstPage,
                                page = 1,
                                loadMoreError = null,
                            )
                        }
                        // 分类浏览(空 query + 指定分类)结果写入分类缓存,供下次秒开。
                        if (query.isBlank() && categoryId != null) {
                            cacheCategoryList(
                                categoryId,
                                response.items,
                                page = 1,
                                canLoadMore = repository.currentProvider != "youtube" && response.items.size >= PageSize,
                            )
                        }
                        // 后台预取列表视频的播放地址,用户点详情时直接可用。
                        prefetchVisiblePlayback(response.items)
                        // 分类浏览就绪后预热左右相邻分类:切 chip 时直接命中缓存。
                        if (query.isBlank() && categoryId != null) prefetchAdjacentCategories()
                        // 首屏成功加载后持久化快照(IO 线程),下次冷启动先渲染。
                        if (query.isBlank() && categoryId != null) {
                            val snapshot = HomeSnapshot(
                                provider = repository.currentProvider,
                                categories = mutableState.value.categories,
                                selectedCategoryId = categoryId,
                                items = response.items,
                                page = 1,
                                canLoadMore = canLoadMoreFirstPage,
                                savedAtEpochMs = System.currentTimeMillis(),
                            )
                            withContext(Dispatchers.IO) { repository.saveHomeSnapshot(snapshot) }
                        }
                        AppLog.i(
                            "Perf",
                            "legacy home first page ready in ${System.currentTimeMillis() - startedAtMs}ms " +
                                "(tab=${categoryId ?: "-"}, count=${response.items.size}, silent=$isSilent)",
                        )
                        return@launch
                    }
                    .onFailure { error ->
                        if (isSilent) {
                            AppLog.w("Search", "silent refresh failed: ${error.message}", error)
                            return@launch
                        }
                        // 总预算已到点:不再自动重试(下一次验证失败就无限循环),
                        // 直接落确定的超时错误态,之后靠网络恢复回调/手动重试恢复。
                        if (deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs) {
                            mutableState.update { state ->
                                if (state.isContentScreen) state
                                else state.copy(loading = false, autoRetrying = false, error = "加载超时，请检查网络后重试")
                            }
                            return@launch
                        }
                        if (attempt < MAX_SEARCH_AUTO_RETRIES && isAutoRetryable(error)) {
                            attempt++
                            val backoff = SEARCH_AUTO_RETRY_BACKOFF_MS[attempt - 1]
                            AppLog.w("Search", "auto retry ${attempt}/$MAX_SEARCH_AUTO_RETRIES in ${backoff}ms: ${error.message}", error)
                            mutableState.update { state ->
                                if (state.isContentScreen) {
                                    state
                                } else {
                                    state.copy(
                                        loading = false,
                                        error = error.message ?: "搜索失败",
                                        autoRetrying = true,
                                    )
                                }
                            }
                            delay(backoff)
                        } else {
                            mutableState.update { state ->
                                if (state.isContentScreen) {
                                    AppLog.w("Search", "discard search error while content is visible: ${error.message}", error)
                                    state
                                } else {
                                    state.copy(loading = false, autoRetrying = false, error = error.message ?: "搜索失败")
                                }
                            }
                            return@launch
                        }
                    }
            }
        }
    }

    fun loadMore() {
        // 已有翻页在飞不重复发起(滚动事件会高频触发;此前 cancel 在飞请求会
        // 卡死 loadingMore,见 fetchMorePage 的 finally 复位注释)。
        if (loadMoreJob?.isActive == true) return
        loadMoreJob = viewModelScope.launch { fetchMorePage() }
    }

    /**
     * 拉取下一页并合并进 items,返回是否还有更多(响应是否满页)。
     *
     * loadMore 与"筛选自动补页"([fillFilteredScreen])共用。**取消安全**:
     * 任何退出路径(成功/失败/协程取消)都复位 loadingMore——原实现取消在飞的
     * 请求后 loadingMore 永久卡 true,后续翻页全被挡死。
     */
    private suspend fun fetchMorePage(): Boolean {
        // YouTube 分类是单页实时 ytsearch,没有翻页令牌。
        if (repository.currentProvider == "youtube") return false
        val current = mutableState.value
        if (current.selectedCategoryId == HomeContinueTabId) return false
        if (current.loading || current.loadingMore || !current.canLoadMore || current.loadMoreError != null) return false
        val nextPage = current.page + 1
        mutableState.update { it.copy(loadingMore = true, loadMoreError = null, error = null) }
        try {
            val response = repository.search(
                current.query,
                current.selectedCategoryId,
                page = nextPage,
                pageSize = PageSize,
            )
            mutableState.update { state ->
                val merged = (state.items + response.items).distinctBy { it.id }
                state.copy(
                    items = merged,
                    total = response.total,
                    loadingMore = false,
                    loadMoreError = null,
                    canLoadMore = repository.currentProvider != "youtube" && response.items.size >= PageSize,
                    page = nextPage,
                )
            }
            // 把翻页后的完整列表写回分类缓存,下次进入该分类时保留已加载的多页内容。
            if (current.query.isBlank() && current.selectedCategoryId != null) {
                val latest = mutableState.value
                cacheCategoryList(
                    current.selectedCategoryId,
                    latest.items,
                    page = nextPage,
                    canLoadMore = repository.currentProvider != "youtube" && response.items.size >= PageSize,
                )
            }
            // 后台预取新增视频的播放地址。
            prefetchVisiblePlayback(response.items)
            // 若是"末尾按下一个/自动续播触发的 loadMore",新页到手后
            // 继续把焦点视频续播下去,补上分页边界的断档。
            val pendingId = pendingAutoAdvanceFromId
            if (pendingId != null) {
                pendingAutoAdvanceFromId = null
                val newItems = mutableState.value.items
                val i = newItems.indexOfFirst { it.id == pendingId }
                if (i >= 0 && i + 1 < newItems.size) {
                    playVideoAt(i + 1, newItems)
                }
            }
            return response.items.size >= PageSize
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            // 续播依赖的分页加载失败:清掉待续播标记,避免悬挂。
            pendingAutoAdvanceFromId = null
            mutableState.update {
                it.copy(
                    loadingMore = false,
                    loadMoreError = error.message ?: "加载更多失败",
                )
            }
            return false
        } finally {
            // 取消路径(如切换分类/筛选补页被替换)也复位 loadingMore,防止卡死。
            if (mutableState.value.loadingMore) {
                mutableState.update { it.copy(loadingMore = false) }
            }
        }
    }

    fun retryLoadMore() {
        if (mutableState.value.loadMoreError == null) return
        mutableState.update { it.copy(loadMoreError = null) }
        loadMore()
    }

    fun selectCategory(category: ContentCategory) {
        // 已选中的分类不再重复搜索，避免焦点自动切换时反复触发无用请求
        if (category.id == mutableState.value.selectedCategoryId) return
        // 防御:播放或详情页期间不应切分类(applyCachedCategory/search 会清空
        // playing/selected,把用户弹回主页)。上游调用者(chip/防抖)有条件检查,
        // 但 ViewModel 层再加一道兜底,杜绝任何遗漏路径。
        if (mutableState.value.isContentScreen) {
            AppLog.w("Nav", "ignore selectCategory while content screen is visible")
            return
        }
        if (category.id == HomeContinueTabId) {
            pendingCategoryId = category.id
            detailsJob?.cancel()
            recoveryJob?.cancel()
            loadMoreJob?.cancel()
            searchJob?.cancel()
            categoryRefreshJob?.cancel()
            pendingAutoAdvanceFromId = null
            // 先切到「继续观看」并转圈,观看历史在 IO 线程读完后再落 items。
            mutableState.update {
                it.copy(
                    query = "",
                    selectedCategoryId = HomeContinueTabId,
                    items = emptyList(),
                    total = 0,
                    page = 1,
                    canLoadMore = false,
                    loading = true,
                    loadingMore = false,
                    loadMoreError = null,
                    error = null,
                    selected = null,
                    playing = null,
                    playingVideo = null,
                    currentPages = null,
                    availableQualities = emptyList(),
                )
            }
            loadContinueTab()
            return
        }
        pendingCategoryId = category.id
        val cached = categoryListCache[category.id]
        if (cached != null && cached.items.isNotEmpty()) {
            // 命中缓存:立即展示,不清空、不 loading 转圈。
            applyCachedCategory(category.id, cached)
            // 缓存过期才后台静默刷新(只更新缓存,不动当前可见列表/焦点)。
            if (System.currentTimeMillis() - cached.timestamp > CategoryCacheTtlMs) {
                refreshCategoryInBackground(category.id)
            }
        } else {
            // 邻居预热可能正在拉这个分类:等它落地后直接命中缓存,避免重复请求
            // (重复请求在老盒子弱网下要多等一个完整 RTT)。等不到就走原阻塞加载。
            val inFlight = categoryPrefetchInFlight[category.id]
            if (inFlight != null) {
                // 等待期间先把 chip 切到目标分类并亮起 loading,避免用户按了 chip 看起来
                // 毫无反应(旧实现静默等待,弱网下要等一个 RTT 才有变化)。
                mutableState.update {
                    it.copy(selectedCategoryId = category.id, query = "", total = 0, loading = true, error = null)
                }
                viewModelScope.launch {
                    inFlight.join()
                    if (pendingCategoryId != category.id) return@launch
                    val prefetched = categoryListCache[category.id]
                    if (prefetched != null && prefetched.items.isNotEmpty()) {
                        applyCachedCategory(category.id, prefetched)
                        prefetchAdjacentCategories()
                    } else {
                        search(query = "", categoryId = category.id)
                    }
                }
            } else {
                // 无缓存(首次进入):正常阻塞加载。
                search(query = "", categoryId = category.id)
            }
        }
    }

    fun refreshWatchHistory() {
        val context = MediaCenterApp.instance ?: return
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) { WatchHistory.entries(context) }
            mutableState.update { it.copy(watchEntries = entries) }
            val current = mutableState.value
            if (current.selectedCategoryId == HomeContinueTabId) {
                val continueItems = entries
                    .filter { it.provider == current.currentProvider && it.positionSeconds >= 30 }
                    .map { entry ->
                        val summary = entry.toVideoSummary()
                        if (entry.page > 0) {
                            summary.copy(title = "第 ${entry.page + 1} 集 · ${summary.title}")
                        } else {
                            summary
                        }
                    }
                if (continueItems.isEmpty() && current.categories.isNotEmpty() && !current.loading) {
                    selectCategory(current.categories.first())
                } else {
                    mutableState.update {
                        it.copy(
                            items = continueItems,
                            total = 0,
                            canLoadMore = false,
                            loading = false,
                            error = null,
                        )
                    }
                }
            }
        }
    }

    fun removeWatchHistory(videoId: String) {
        val context = MediaCenterApp.instance ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                WatchHistory.remove(context, videoId)
                PlaybackPositionStore.remove(context, videoId)
                context.getSharedPreferences("playback", Context.MODE_PRIVATE).edit {
                    remove("pos_$videoId")
                }
            }
            refreshWatchHistory()
        }
    }

    fun restartWatchHistory(videoId: String, onDone: (() -> Unit)? = null) {
        val context = MediaCenterApp.instance ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                WatchHistory.resetProgress(context, videoId)
                PlaybackPositionStore.remove(context, videoId)
                context.getSharedPreferences("playback", Context.MODE_PRIVATE).edit {
                    remove("pos_$videoId")
                }
            }
            refreshWatchHistory()
            onDone?.invoke()
        }
    }

    private fun applyCachedCategory(categoryId: String, cached: CategoryCacheEntry) {
        // 取消上一个分类正在进行的列表/详情请求,直接切到缓存内容,绝不进 loading。
        detailsJob?.cancel()
        recoveryJob?.cancel()
        loadMoreJob?.cancel()
        searchJob?.cancel()
        categoryRefreshJob?.cancel()
        pendingAutoAdvanceFromId = null
        pendingCategoryId = categoryId
        mutableState.update {
            it.copy(
                query = "",
                selectedCategoryId = categoryId,
                items = cached.items,
                total = 0,
                loading = false,
                loadingMore = false,
                loadMoreError = null,
                canLoadMore = cached.canLoadMore,
                page = cached.page,
                error = null,
                selected = null,
                playing = null,
                playingVideo = null,
                currentPages = null,
                availableQualities = emptyList(),
            )
        }
        AppLog.i(
            "Perf",
            "legacy home category cache hit: tab=$categoryId (items=${cached.items.size})",
        )
        prefetchAdjacentCategories()
    }

    private fun refreshCategoryInBackground(categoryId: String) {
        categoryRefreshJob?.cancel()
        categoryRefreshJob = viewModelScope.launch {
            runCatchingCancellable {
                repository.search("", categoryId, page = 1, pageSize = PageSize)
            }
                .onSuccess { response ->
                    // 只刷新缓存,不触碰当前可见列表与焦点;新数据下次进入该分类时生效。
                    // 这样后台刷新永远不会把用户从当前网格/页面弹走。
                    cacheCategoryList(
                        categoryId,
                        response.items,
                        page = 1,
                        canLoadMore = repository.currentProvider != "youtube" && response.items.size >= PageSize,
                    )
                }
                .onFailure { error ->
                    AppLog.w("Search", "background category refresh failed: ${error.message}", error)
                }
        }
    }

    /**
     * 相邻分类预热:当前分类内容就绪后,后台顺序拉取左右邻居第一页进
     * categoryListCache。老盒子弱网下切 chip 常要等一次完整目录请求;预取后
     * 切过去直接命中缓存。youtube 实时通道不预热,失败静默。
     */
    private fun prefetchAdjacentCategories() {
        if (repository.currentProvider == "youtube") return
        val state = mutableState.value
        if (state.categories.isEmpty() || state.isContentScreen || state.loading) return
        val currentId = state.selectedCategoryId ?: return
        val ids = state.categories.map { it.id }
        val index = ids.indexOf(currentId)
        if (index < 0) return
        val candidates = listOfNotNull(ids.getOrNull(index - 1), ids.getOrNull(index + 1))
            .filter { it != currentId }
            .filter { categoryId ->
                val cached = categoryListCache[categoryId]
                cached == null || System.currentTimeMillis() - cached.timestamp >= CategoryCacheTtlMs
            }
            .filter { categoryPrefetchInFlight[it] == null }
        if (candidates.isEmpty()) return
        categoryPrefetchJob?.cancel()
        categoryPrefetchJob = viewModelScope.launch {
            for (categoryId in candidates) {
                if (repository.currentProvider == "youtube") return@launch
                val job = viewModelScope.launch { prefetchCategory(categoryId) }
                categoryPrefetchInFlight[categoryId] = job
                try {
                    job.join()
                } finally {
                    // 父任务被取消(切源/再次切类)时也要清理,否则该分类会被
                    // 永久标记为"预热在途",之后再也预热不到它。
                    categoryPrefetchInFlight.remove(categoryId)
                }
            }
        }
    }

    private suspend fun prefetchCategory(categoryId: String) {
        val startedAtMs = System.currentTimeMillis()
        runCatchingCancellable {
            repository.search("", categoryId, page = 1, pageSize = PageSize)
        }
            .onSuccess { response ->
                cacheCategoryList(
                    categoryId,
                    response.items,
                    page = 1,
                    canLoadMore = repository.currentProvider != "youtube" &&
                        response.items.size >= PageSize,
                )
                AppLog.i(
                    "Perf",
                    "legacy home category preloaded tab=$categoryId in " +
                        "${System.currentTimeMillis() - startedAtMs}ms (items=${response.items.size})",
                )
            }
            .onFailure { error ->
                AppLog.w("Search", "prefetch category $categoryId failed: ${error.message}", error)
            }
    }

    fun openDetails(video: VideoSummary, autoPlay: Boolean = false, page: Int = 0) {
        // 新视频重开自动调档:上一个视频里用户手动选档的「暂停自动」不跨视频生效。
        autoQualitySuspended = false
        detailsJob?.cancel()
        detailsJob = viewModelScope.launch {
            // 切换视频时清掉上一个视频的选集/清晰度,否则解析完成前详情页会
            // 短暂展示上一部视频的「选集 · 第 X/Y 集」与清晰度 chips(可点击,
            // 且会用旧 pages 去切新视频分页)。
            currentPlaybackQn = 0
            mutableState.update {
                it.copy(
                    loading = true,
                    error = null,
                    errorIsQualitySwitch = false,
                    failedQualityQn = 0,
                    currentPages = null,
                    availableQualities = emptyList(),
                )
            }
            val details = repository.details(video)
            // 如果列表预取已缓存该视频的播放地址,直接写入 selected。
            // 只认未过期条目(5 分钟 TTL):过期直链签名多已失效,按未命中重新解析。
            val cached = freshCachedPlayback(video.id)
            if (cached != null) {
                // 缓存命中同样要走起播自适应:预取缓存里存的是服务端原始顺序(最高档在前),
                // 只在新解析路径做自适应会让「进过的视频」永远按最高档起播。
                val cachedOptions = adoptAdaptiveInitial(repository.currentProvider, cached.options)
                // 缓存命中必须同时回填当前 qn 与可用清晰度:否则 play() 发现
                // stream.qn != currentPlaybackQn(0) 会再解析一次(多等 1~10s),
                // 详情页清晰度 chips 也会缺失。
                currentPlaybackQn = cachedOptions.firstOrNull()?.qn ?: 0
                mutableState.update {
                    it.copy(selected = details.copy(playbackOptions = cachedOptions), loading = false,
                            currentPages = cached.pages,
                            availableQualities = cached.availableQualities)
                }
                refreshResumeInfo()
                if (autoPlay) {
                    val p = cached.pages
                    if (page > 0 && p != null && page < p.totalPages) {
                        selectPage(page)
                    } else if (p != null && p.currentPage != 0 && page == 0) {
                        selectPage(0)
                    } else {
                        cachedOptions.firstOrNull()?.let { play(it) }
                    }
                }
                return@launch
            }
            // 未预取:解析播放地址期间保持 loading=true。详情页会盖加载态遮罩,
            // 避免 1~3s 内把「暂无可播放视频」误报成错误(此前会闪错误态,
            // 解析成功整页重建后焦点还会丢失)。
            mutableState.update { it.copy(selected = details, loading = true) }
            // 先按首页读一次断点(分页信息未知);解析完成后再按真实分页刷新。
            refreshResumeInfo()
            runCatchingCancellable { repository.playbackOptions(details) }
                .onSuccess { result ->
                    // 起播自适应:按上次会话的带宽估计把「能播的最高档」提到首位。
                    val adaptedOptions = adoptAdaptiveInitial(repository.currentProvider, result.options)
                    currentPlaybackQn = adaptedOptions.firstOrNull()?.qn ?: 0
                    // 详情页解析成功也补一次首段预热(可见列表预取可能已淘汰该条)。
                    adaptedOptions.firstOrNull()?.let { option ->
                        MediaCenterApp.instance?.let { context ->
                            LegacyPlaybackMediaCache.prefetchInitialBytes(
                                context,
                                option.url,
                                option.mimeType,
                                hasAudioTrack = !option.audioUrl.isNullOrBlank(),
                            )
                        }
                    }
                    mutableState.update { state ->
                        if (state.selected?.id != details.id) return@update state
                        state.copy(loading = false,
                                   selected = state.selected.copy(playbackOptions = adaptedOptions),
                                   currentPages = result.pages,
                                   availableQualities = result.availableQualities)
                    }
                    refreshResumeInfo()
                    if (autoPlay) {
                        val p = result.pages
                        if (page > 0 && p != null && page < p.totalPages) {
                            selectPage(page)
                        } else if (p != null && p.currentPage != 0 && page == 0) {
                            selectPage(0)
                        } else {
                            result.options.firstOrNull()?.let { play(it) }
                        }
                    }
                }
                .onFailure { error ->
                    // 解析失败说明缓存里的直链大概率已失效:清条目,下次进详情重新解析。
                    invalidateCachedPlayback(details.id)
                    mutableState.update { state ->
                        if (state.selected?.id != details.id) return@update state
                        state.copy(
                            loading = false,
                            error = error.message ?: "解析播放地址失败",
                            errorIsQualitySwitch = false,
                        )
                    }
                }
        }
    }

    /**
     * 多P视频选页:切换到指定页码,解析该页播放地址后更新 selected。
     */
    fun selectPage(pageIndex: Int) {
        val current = mutableState.value
        val selected = current.selected ?: return
        val pages = current.currentPages ?: return
        if (pageIndex < 0 || pageIndex >= pages.totalPages) return
        if (pageIndex == pages.currentPage) return
        switchPlaybackPage(selected.id, pageIndex, pages)
    }

    fun play(stream: PlaybackOption) {
        playbackSession++
        playbackRecoveryAttempts = 0
        val current = mutableState.value
        val selected = current.selected
        val video = current.playingVideo
            ?: selected?.let { sel -> current.items.find { it.id == sel.id } }
        AppLog.i("Playback", "play requested video=${selected?.id ?: "<none>"} option=${stream.id} kind=${stream.kind}")
        if (selected == null) {
            AppLog.w("Playback", "play() called with selected==null, ignoring to avoid unrecoverable state")
            return
        }
        // 起播时并行拉合集队列:与播放解析互不阻塞,失败静默回落列表续播语义。
        loadCollectionFor(selected.id)
        // 选不同清晰度时重新请求 playurl,使用 durl(完整 MP4)播放
        if (stream.qn > 0 && stream.qn != currentPlaybackQn) {
            switchQuality(selected, stream, video)
            return
        }
        // 如果 playbackOptions 已由 openDetails 后台自动解析好,直接取用,
        // 避免每次点播放都重调 B 站 API(耗时 5-15s)。
        val cached = selected.playbackOptions
        if (cached.isNotEmpty()) {
            val match = cached.firstOrNull { it.id == stream.id }
                ?: cached.firstOrNull { it.label == stream.label }
            if (match != null) {
                currentPlaybackQn = match.qn
                mutableState.update {
                    it.copy(playing = match, playingVideo = video, errorIsQualitySwitch = false, failedQualityQn = 0)
                }
                return
            }
        }
        detailsJob?.cancel()
        recoveryJob?.cancel()
        detailsJob = viewModelScope.launch {
            mutableState.update { it.copy(loading = true, error = null, recoveringPlayback = false, switchingQuality = false) }
            runCatchingCancellable { repository.playbackOptions(selected) }
                .onSuccess { result ->
                    // 详情缓存已过期、播放时重新解析的路径同样要自适应:匹配不到目标档时
                    // 用「按带宽选出的档」而不是列表首档(最高档)。
                    val options = adoptAdaptiveInitial(repository.currentProvider, result.options)
                    val freshStream = options.firstOrNull { it.id == stream.id }
                        ?: options.firstOrNull { it.label == stream.label }
                        ?: options.firstOrNull()
                    mutableState.update { state ->
                        // 用户已切到别的视频:迟到的解析结果不写回,只复位 loading。
                        if (state.selected?.id != selected.id) {
                            state.copy(loading = false)
                        } else if (freshStream == null) {
                            // 解析成功但一档可播地址都没有:与 HEAD 原逻辑一致,给出错误而非 playing=null。
                            state.copy(
                                loading = false,
                                playing = null,
                                error = "该视频暂无可播放清晰度",
                                errorIsQualitySwitch = false,
                                failedQualityQn = 0,
                            )
                        } else {
                            // 与实际写入 playing 的流同步。
                            currentPlaybackQn = freshStream.qn
                            state.copy(
                                loading = false,
                                errorIsQualitySwitch = false,
                                failedQualityQn = 0,
                                selected = state.selected.copy(playbackOptions = options),
                                playing = freshStream,
                                playingVideo = video ?: state.playingVideo,
                            )
                        }
                    }
                }
                .onFailure { error ->
                    mutableState.update { state ->
                        if (state.selected?.id != selected.id) {
                            state.copy(loading = false)
                        } else {
                            state.copy(
                                loading = false,
                                playing = null,
                                error = error.message ?: "刷新播放地址失败",
                                errorIsQualitySwitch = false,
                            )
                        }
                    }
                }
        }
    }

    // 切换到指定清晰度后播放，重新请求 playurl 获取该清晰度的 durl。
    private fun switchQuality(selected: VideoDetails, stream: PlaybackOption, video: VideoSummary?) {
        // 同档早退必须对比**实际播放流**:currentPlaybackQn 只在部分路径赋值,经 ↓ 切视频/
        // 多P切页/自动恢复后已是陈旧值,旧实现据此早退会让用户选同 qn 被静默忽略且无反馈。
        val playingQn = mutableState.value.playing?.qn ?: 0
        if (stream.qn > 0 && stream.qn == playingQn) {
            // 同档无需重新解析(直接复用当前流);播放页同档再点一次只会白等 5~15s。
            AppLog.i("Playback", "switchQuality ignored: same qn ${stream.qn} (playing qn=$playingQn)")
            return
        }
        detailsJob?.cancel()
        recoveryJob?.cancel()
        // YouTube 的一次解析返回全档直链,切档可直接复用已解析档位、立即续播;
        // 重新解析要多等一次网络往返(实测 12~50s),是切档卡顿的主因之一。
        // B 站每档 durl 需按 qn 单独请求,不能复用(见 QualitySwitch 的判据)。
        val reused = QualitySwitch.reuseTarget(
            provider = repository.currentProvider,
            options = mutableState.value.selected?.playbackOptions.orEmpty(),
            targetQn = stream.qn,
        )
        if (reused != null) {
            currentPlaybackQn = reused.qn
            mutableState.update { state ->
                if (state.selected?.id != selected.id) return@update state
                state.copy(
                    loading = false,
                    switchingQuality = false,
                    errorIsQualitySwitch = false,
                    failedQualityQn = 0,
                    recoveringPlayback = false,
                    playing = reused,
                    playingVideo = video ?: state.playingVideo,
                )
            }
            AppLog.i("Playback", "switchQuality reused resolved qn=${reused.qn} (skip re-resolve)")
            refreshResumeInfo()
            return
        }
        detailsJob = viewModelScope.launch {
            mutableState.update {
                it.copy(
                    loading = true,
                    error = null,
                    errorIsQualitySwitch = false,
                    failedQualityQn = 0,
                    recoveringPlayback = false,
                    switchingQuality = true,
                )
            }
            runCatchingCancellable { repository.playbackOptions(selected, stream.qn) }
                .onSuccess { result ->
                    // 优先按 qn 精确匹配目标档:YouTube 解析返回全档(降序),合成 id
                    // (quality-<qn>)/label 都对不上,旧实现回落到 firstOrNull()=最高档,
                    // 用户选 480P 却被静默切到 2160P。B 站单档流再按 id/label 兜底。
                    val fresh = result.options.firstOrNull { it.qn == stream.qn }
                        ?: result.options.firstOrNull { it.id == stream.id }
                        ?: result.options.firstOrNull { it.label == stream.label }
                        ?: result.options.firstOrNull()
                    // 与实际写入 playing 的流同步,而非目标 qn(兜底匹配时 fresh.qn 可能不等于 stream.qn)。
                    currentPlaybackQn = fresh?.qn ?: 0
                    mutableState.update { state ->
                        if (state.selected?.id != selected.id) return@update state
                        state.copy(
                            loading = false,
                            switchingQuality = false,
                            errorIsQualitySwitch = false,
                            failedQualityQn = 0,
                            selected = state.selected.copy(playbackOptions = result.options),
                            playing = fresh,
                            playingVideo = video ?: state.playingVideo,
                            currentPages = result.pages,
                            availableQualities = result.availableQualities,
                        )
                    }
                    refreshResumeInfo()
                }
                .onFailure { error ->
                    mutableState.update { state ->
                        if (state.selected?.id != selected.id) return@update state
                        state.copy(
                            loading = false,
                            switchingQuality = false,
                            // 标记为切档失败:播放页遮罩标题改「切换清晰度失败」,「重试」重切目标 qn
                            error = error.message ?: "切换清晰度失败",
                            errorIsQualitySwitch = true,
                            failedQualityQn = stream.qn,
                        )
                    }
                }
        }
    }

    /**
     * 起播档位自适应:按上次会话的带宽估计,把「最可能顺利起播」的档位提到首位。
     * 只对带码率信息的 provider(目前是 YouTube)生效;没有估计/没有码率时原样返回。
     */
    private fun adoptAdaptiveInitial(provider: String, options: List<PlaybackOption>): List<PlaybackOption> {
        if (provider != "youtube" || options.size < 2 || estimateKbps <= 0) return options
        val preferred = AdaptiveQuality.initialOption(options, estimateKbps, AdaptiveInitialMaxQn)
        if (preferred == null) {
            // 没有可评估码率的档位(如 B 站)或带宽估计不足时保持原逻辑;打一行便于排查
            // 「为什么没自适应」:estimate=0 表示还没积累到有效样本。
            AppLog.d("Playback", "adaptive initial skipped (estimate=${estimateKbps}kbps, no-bitrate)")
            return options
        }
        AppLog.i(
            "Playback",
            "adaptive initial qn=${preferred.qn} (bitrate=${preferred.bitrateKbps}kbps estimate=${estimateKbps}kbps)",
        )
        if (options.firstOrNull()?.id == preferred.id) return options
        return listOf(preferred) + options.filter { it.id != preferred.id }
    }

    /**
     * 播放中的带宽采样(由 UI 层在 READY 且顺畅播放时每若干秒调用一次)。
     *
     * 决策:带宽足够升一档就升(逐档、带余量、带冷却),明显不足则降一档;
     * 缓冲很浅时不动作——切档要重建播放器,浅缓冲下用户能看到转圈。
     */
    /**
     * @param canSwitch 当前是否 READY 且 playWhenReady。弱网大部分时间在缓冲,采样必须
     *   照常进行(否则估计永远建不起来、起播自适应永远不触发),但调档只允许在顺畅播放时做。
     */
    fun onBandwidthSample(sampleKbps: Long, bufferedMs: Long, canSwitch: Boolean) {
        if (sampleKbps <= 0) return
        estimateKbps = BandwidthHistoryCore.nextEstimate(estimateKbps, sampleKbps)
        bandwidthStore?.record(sampleKbps)
        if (!canSwitch) return
        if (autoQualitySuspended) return
        val state = mutableState.value
        val current = state.playing ?: return
        val selected = state.selected ?: return
        if (selected.playbackOptions.size < 2 || current.bitrateKbps <= 0) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastAutoSwitchAtMs < AutoSwitchCooldownMs) return
        val target = AdaptiveQuality.upgradeTarget(selected.playbackOptions, current.qn, estimateKbps)
            ?: AdaptiveQuality.lowerOption(selected.playbackOptions, current.qn)
                ?.takeIf { AdaptiveQuality.shouldDowngrade(current, estimateKbps) }
        if (target == null) return
        // 升档需要一定缓冲垫底(降档同理):缓冲不足时等到下一个采样点再看。
        val bufferedEnough = bufferedMs >= AutoSwitchMinBufferedMs
        val upgrading = target.qn > current.qn
        if (upgrading && !bufferedEnough) return
        lastAutoSwitchAtMs = now
        AppLog.i(
            "Playback",
            "auto quality switch qn ${current.qn} -> ${target.qn} " +
                "(estimate=${estimateKbps}kbps buffered=${bufferedMs}ms)",
        )
        switchQuality(selected, target, state.playingVideo)
    }

    /**
     * 播放页清晰度切换入口(清晰度弹窗回调):按目标 qn 重新解析 playurl 并续播。
     * 与播放中恢复流程共用 [switchQuality];目标 qn 与当前一致或非法时忽略。
     */
    fun selectPlaybackQuality(qn: Int) {
        val state = mutableState.value
        val selected = state.selected ?: return
        val current = state.playing ?: return
        // 用户明确选了档位:本次播放不再自动升/降档,避免刚选完就被改回去。
        autoQualitySuspended = true
        if (qn <= 0 || qn == current.qn) return
        // 合成目标 qn 的占位 option:switchQuality 只取 qn 重新解析,
        // 解析结果里按 id/label 匹配不到时取新结果唯一选项(见 switchQuality)。
        val target = PlaybackOption(
            id = "quality-$qn",
            kind = "vod",
            label = "清晰度 $qn",
            url = "",
            qn = qn,
        )
        switchQuality(selected, target, state.playingVideo)
    }

    /**
     * 播放“持续稳定”信号:同一播放地址已连续顺畅播放超过稳定窗口(由 UI 层计时,
     * 见 MainActivity 的稳定计时器)时调用,表示这条流确实可用,可以把恢复额度清零、
     * 重新积攒。**不要**在 STATE_READY 一就绪时就调用——“就绪即失败”的流会借此
     * 反复复位计数器,使 [MaxPlaybackRecoveryAttempts] 失效并陷入无限恢复循环。
     */
    fun playbackSustained(streamId: String) {
        if (mutableState.value.playing?.id == streamId) {
            if (playbackRecoveryAttempts > 0) {
                AppLog.i("Playback", "stream $streamId sustained, reset recovery budget (was $playbackRecoveryAttempts)")
            }
            playbackRecoveryAttempts = 0
        }
    }

    fun playbackFailed(
        message: String,
        recoverable: Boolean = false,
    ) {
        val current = mutableState.value
        val failedOption = current.playing
        val fallbackSelected = current.selected
            ?: current.playingVideo?.toPlaybackFailureDetails(failedOption)
        // 播放失败先清该视频的预取条目:恢复流程会重新解析拿新鲜直链,
        // 不能让旧条目在恢复成功后又被下一次进详情复用回去。
        fallbackSelected?.let { invalidateCachedPlayback(it.id) }
        // 短期 URL 失效 / 瞬时 5xx / CDN 断流且仍有恢复额度时,自动刷新播放地址
        // 并尝试切换清晰度续播,不打断用户;额度耗尽或非瞬时错误才落到错误态。
        if (recoverable && fallbackSelected != null && failedOption != null &&
            playbackRecoveryAttempts < MaxPlaybackRecoveryAttempts
        ) {
            if (current.selected == null) {
                mutableState.update { it.copy(selected = fallbackSelected) }
            }
            playbackRecoveryAttempts++
            AppLog.w(
                "Playback",
                "failed (recoverable) video=${fallbackSelected.id} option=${failedOption.id} " +
                    "-> recover attempt $playbackRecoveryAttempts/$MaxPlaybackRecoveryAttempts: $message",
            )
            recoverPlayback(
                session = playbackSession,
                videoId = fallbackSelected.id,
                failedOption = failedOption,
                fallbackMessage = message,
            )
            return
        }
        AppLog.w(
            "Playback",
            "failed video=${fallbackSelected?.id} option=${failedOption?.id} recoverable=$recoverable " +
                "attempts=$playbackRecoveryAttempts -> show error, back to ${if (fallbackSelected != null) "details" else "home"}: $message",
        )
        playbackRecoveryAttempts = 0
        // 错误处理:清 playing 保留 selected(无论是原本就有,还是 fallback 的占位),
        // 让 UI 留在详情页显示错误原因。
        mutableState.update {
            it.copy(
                selected = fallbackSelected ?: it.selected,
                playing = null,
                error = message,
                errorIsQualitySwitch = false,
                failedQualityQn = 0,
            )
        }
    }

    /**
     * 可恢复播放失败后的自动恢复。先按 [playbackRecoveryAttempts] 做指数退避,给
     * 上游短期 URL 刷新留出时间,再重新拉取 [videoId] 的播放选项拿到新鲜地址。
     * 选档策略见 [PlaybackRecovery.candidate]:首次重试**同一清晰度**(多为签名过期或
     * 回源 warmup,同源重试最可能恢复),之后逐次**降一档**——弱网/高码率是常见失败
     * 原因,继续同档重试只会白等;已到最低档则留在最低档。仍取不到可播放
     * 选项时落错误态。退避期间用户离开播放页或切换了清晰度则放弃,不写回过期状态。
     */
    private fun recoverPlayback(
        session: Long,
        videoId: String,
        failedOption: PlaybackOption,
        fallbackMessage: String,
    ) {
        val attempt = playbackRecoveryAttempts
        recoveryJob?.cancel()
        recoveryJob = viewModelScope.launch {
            mutableState.update { it.copy(loading = true, error = null, recoveringPlayback = true, switchingQuality = false) }
            delay(attempt.coerceIn(1, MaxPlaybackRecoveryAttempts) * PlaybackRecoveryBackoffStepMs)
            val afterDelay = mutableState.value
            // 退避期间用户离开播放页或切换了清晰度 → 放弃恢复
            if (session != playbackSession ||
                afterDelay.selected?.id != videoId ||
                afterDelay.playing?.id != failedOption.id
            ) {
                AppLog.d("Playback", "recover attempt $attempt aborted: user left or switched stream")
                mutableState.update { it.copy(loading = false, recoveringPlayback = false) }
                return@launch
            }
            val currentSelected = afterDelay.selected
            if (currentSelected == null) {
                mutableState.update { it.copy(loading = false, recoveringPlayback = false) }
                return@launch
            }
            val qn = currentPlaybackQn
            runCatchingCancellable {
                if (qn > 0) repository.playbackOptions(currentSelected, qn)
                else repository.playbackOptions(currentSelected)
            }.onSuccess { result ->
                    val options = result.options
                    // 选档与新版 media_app 对齐:首次同档重试(签名过期/回源 warmup),
                    // 之后逐次降一档——弱网/高码率是最常见的失败原因,此前要到最后一次
                    // 才降档,前两次等于白等;到最低档后留在最低档,不再上跳。
                    val candidate = PlaybackRecovery.candidate(
                        options = options,
                        failedId = failedOption.id,
                        failedQn = failedOption.qn,
                        attempt = attempt,
                    )
                    AppLog.i(
                        "Playback",
                        "recover attempt $attempt fetched ${options.size} options, " +
                            "candidate=${candidate?.id ?: "<none>"}",
                    )
                    mutableState.update { state ->
                        if (session != playbackSession ||
                            state.selected?.id != videoId ||
                            state.playing?.id != failedOption.id
                        ) {
                            state.copy(loading = false, recoveringPlayback = false)
                        } else if (candidate == null) {
                            state.copy(
                                loading = false,
                                recoveringPlayback = false,
                                playing = null,
                                error = fallbackMessage,
                            )
                        } else {
                            // 最终尝试会切到下一档/回绕首档:同步实际写入 playing 的 qn,
                            // 否则下一次自动恢复仍按旧档重新解析。
                            currentPlaybackQn = candidate.qn
                            state.copy(
                                loading = false,
                                recoveringPlayback = false,
                                selected = state.selected.copy(playbackOptions = options),
                                playing = candidate,
                            )
                        }
                    }
                }
                .onFailure { error ->
                    AppLog.w("Playback", "recover attempt $attempt fetch failed for video=$videoId", error)
                    mutableState.update { state ->
                        if (session != playbackSession ||
                            state.selected?.id != videoId ||
                            state.playing?.id != failedOption.id
                        ) {
                            state.copy(loading = false, recoveringPlayback = false)
                        } else {
                            state.copy(
                                loading = false,
                                recoveringPlayback = false,
                                playing = null,
                                error = error.message ?: fallbackMessage,
                            )
                        }
                    }
                }
        }
    }

    fun refreshSelectedPlayback() {
        val selected = mutableState.value.selected ?: return
        // 手动重试先清预取条目:必须拿新鲜直链,否则重试可能原样命中失效缓存。
        invalidateCachedPlayback(selected.id)
        detailsJob?.cancel()
        recoveryJob?.cancel()
        detailsJob = viewModelScope.launch {
            mutableState.update { it.copy(loading = true, error = null, errorIsQualitySwitch = false, failedQualityQn = 0, recoveringPlayback = false, switchingQuality = false) }
            runCatchingCancellable { repository.playbackOptions(selected) }
                .onSuccess { result ->
                    val options = result.options
                    // 手动重试拿到的是新鲜直链:回填缓存并刷新时间戳,供切页/续播复用。
                    if (options.isNotEmpty()) putCachedPlayback(selected.id, result)
                    mutableState.update { state ->
                        if (state.selected?.id != selected.id) {
                            state.copy(loading = false)
                        } else {
                            state.copy(
                                loading = false,
                                selected = state.selected.copy(playbackOptions = options),
                                error = if (options.isEmpty()) "该视频暂无可播放清晰度" else null,
                                errorIsQualitySwitch = false,
                            )
                        }
                    }
                    refreshResumeInfo()
                }
                .onFailure { error ->
                    mutableState.update { state ->
                        if (state.selected?.id != selected.id) {
                            state.copy(loading = false)
                        } else {
                            state.copy(
                                loading = false,
                                error = error.message ?: "刷新播放地址失败",
                            )
                        }
                    }
                }
        }
    }

    /**
     * 播放“下一个”:当前多P视频有下一页时切页,否则跳转列表下一个视频。
     * 已是列表末尾时触发 loadMore 自动续播。
     */
    fun playNext() {
        val current = mutableState.value
        val curId = current.playingVideo?.id ?: current.selected?.id ?: return
        val items = current.items
        // 多P切页:优先用 UI state 的 currentPages(权威来源),回退到预取缓存。
        val pages = current.currentPages ?: freshCachedPlayback(curId)?.pages
        if (pages != null && pages.totalPages > 1) {
            val nextPage = pages.currentPage + 1
            if (nextPage < pages.totalPages) {
                AppLog.i("Nav", "playNext -> page $nextPage/${pages.totalPages} for $curId")
                switchPlaybackPage(curId, nextPage, pages)
                return
            }
        }
        // 合集优先:当前视频在合集队列里时按服务端剧集顺序推进(优先于目录列表顺序);
        // 不在队列里(未入合集/拉取失败)才回落列表续播。队列里已是最后一集时同样
        // 回落列表下一个,保持 legacy 自动连播不断档(与新版"到尾停住"的差异取舍)。
        val cIdx = collectionIndexOf(curId)
        if (cIdx >= 0 && cIdx + 1 < collectionItems.size) {
            collectionCurrentIndex = cIdx + 1
            pendingAutoAdvanceFromId = null
            AppLog.i("Nav", "playNext -> collection episode ${cIdx + 2}/${collectionItems.size} for $curId")
            playVideoAt(cIdx + 1, collectionItems, prefetchNextPage = false)
            return
        }
        // 多P已播完或单P视频:跳到列表下一个视频。
        val idx = items.indexOfFirst { it.id == curId }
        if (idx < 0) return
        val nextIndex = idx + 1
        if (nextIndex >= items.size) {
            if (current.canLoadMore) {
                pendingAutoAdvanceFromId = curId
                if (!current.loadingMore) loadMore()
            }
            return
        }
        pendingAutoAdvanceFromId = null
        AppLog.i("Nav", "playNext to index $nextIndex of ${items.size}")
        playVideoAt(nextIndex, items)
    }

    /**
     * 播放“上一个”:只在当前已加载列表内回退,不跨页反向加载历史页。
     */
    fun playPrevious() {
        val current = mutableState.value
        val curId = current.playingVideo?.id ?: current.selected?.id ?: return
        val items = current.items
        // 多P切页:优先用 UI state 的 currentPages(权威来源),回退到预取缓存。
        val pages = current.currentPages ?: freshCachedPlayback(curId)?.pages
        if (pages != null && pages.totalPages > 1) {
            val prevPage = pages.currentPage - 1
            if (prevPage >= 0) {
                AppLog.i("Nav", "playPrevious -> page $prevPage/${pages.totalPages} for $curId")
                switchPlaybackPage(curId, prevPage, pages)
                return
            }
        }
        // 合集优先于列表上一个(与 playNext 对称):队列里有前一集就按合集顺序回退。
        val cIdx = collectionIndexOf(curId)
        if (cIdx > 0) {
            collectionCurrentIndex = cIdx - 1
            pendingAutoAdvanceFromId = null
            AppLog.i("Nav", "playPrevious -> collection episode $cIdx/${collectionItems.size} for $curId")
            playVideoAt(cIdx - 1, collectionItems, prefetchNextPage = false)
            return
        }
        // 多P已在第一集或单P视频:跳到列表上一个视频。
        val idx = items.indexOfFirst { it.id == curId }
        if (idx <= 0) return
        pendingAutoAdvanceFromId = null
        AppLog.i("Nav", "playPrevious to index ${idx - 1} of ${items.size}")
        playVideoAt(idx - 1, items, prefetchNextPage = false)
    }

    /**
     * 切换多P视频到指定分页:解析该页播放地址并同步更新 UI state(playing +
     * currentPages)与预取缓存。供 selectPage/playNext/playPrevious 共用,
     * 确保 currentPages 和 playbackCache 始终一致。
     */
    private fun switchPlaybackPage(bvid: String, pageIndex: Int, pages: PlaybackPages) {
        val updatedPages = pages.copy(currentPage = pageIndex)
        playbackCache[bvid]?.let { cached ->
            playbackCache[bvid] = cached.copy(result = cached.result.copy(pages = updatedPages))
        }
        playbackSession++
        detailsJob?.cancel()
        recoveryJob?.cancel()
        detailsJob = viewModelScope.launch {
            mutableState.update {
                it.copy(loading = true, error = null, currentPages = updatedPages, recoveringPlayback = false, switchingQuality = false)
            }
            runCatchingCancellable { repository.resolvePagePlayback(bvid, pageIndex) }
                .onSuccess { options ->
                    val option = options.firstOrNull()
                    // 与实际写入 playing 的流同步(多P切页后档位可能与上一页不同)。
                    currentPlaybackQn = option?.qn ?: 0
                    mutableState.update { state ->
                        if (state.selected?.id != bvid) return@update state
                        state.copy(
                            loading = false,
                            selected = state.selected.copy(playbackOptions = options),
                            playing = option,
                            currentPages = state.currentPages?.copy(currentPage = pageIndex) ?: updatedPages,
                        )
                    }
                }
                .onFailure { error ->
                    mutableState.update { state ->
                        if (state.selected?.id != bvid) return@update state
                        state.copy(loading = false, currentPages = pages, error = error.message ?: "切换分页失败")
                    }
                }
        }
    }

    /**
     * 拉取列表中第 [index] 条视频的详情并以默认(最高)清晰度直接开播。
     * 失败时**清空 playing**:让 UI 从播放页退回详情页,而不是把用户困在
     * 一帧"已结束/卡死"的播放画面上(播放页本身不渲染错误态)。
     */
    private fun playVideoAt(
        index: Int,
        items: List<VideoSummary>,
        prefetchNextPage: Boolean = true,
    ) {
        playbackRecoveryAttempts = 0
        playbackSession++
        val nextVideo = items[index]
        val session = playbackSession
        AppLog.i("Playback", "playVideoAt index=$index video=${nextVideo.id}")
        // 临近列表末尾时顺便预取下一页,保证“下一个”能持续可用
        if (prefetchNextPage && index >= items.size - 3) loadMore()
        detailsJob?.cancel()
        recoveryJob?.cancel()
        detailsJob = viewModelScope.launch {
            mutableState.update { it.copy(loading = true, error = null, recoveringPlayback = false, switchingQuality = false) }
            runCatchingCancellable {
                val details = repository.details(nextVideo)
                val result = repository.playbackOptions(details)
                Triple(details.copy(playbackOptions = result.options), result.pages, result.availableQualities)
            }
                .onSuccess { (details, pages, qualities) ->
                    if (session != playbackSession) return@onSuccess
                    val option = details.playbackOptions.firstOrNull()
                    // 与实际写入 playing 的流同步(↓/自动续播换了视频,旧 qn 已失效)。
                    currentPlaybackQn = option?.qn ?: 0
                    if (option == null) {
                        AppLog.w("Playback", "video ${details.id} has no playable option")
                        mutableState.update {
                            it.copy(
                                loading = false,
                                selected = details,
                                playingVideo = nextVideo,
                                playing = null,
                                currentPages = pages,
                                availableQualities = qualities,
                                error = "该视频暂无可播放清晰度",
                            )
                        }
                    } else {
                        mutableState.update {
                            it.copy(
                                loading = false,
                                selected = details,
                                playingVideo = nextVideo,
                                playing = option,
                                currentPages = pages,
                                availableQualities = qualities,
                            )
                        }
                        // 起播成功后拉合集队列(切集进来的视频同样适用),供下一次续播按合集顺序推进。
                        loadCollectionFor(nextVideo.id)
                    }
                }
                .onFailure { error ->
                    if (session != playbackSession) return@onFailure
                    AppLog.w("Playback", "playVideoAt failed for ${nextVideo.id}: ${error.message}")
                    mutableState.update {
                        it.copy(
                            loading = false,
                            selected = nextVideo.toPlaybackFailureDetails(null),
                            playingVideo = nextVideo,
                            playing = null,
                            error = error.message ?: "播放下一个失败",
                        )
                    }
                }
        }
    }

    /** 切换视频源:清空当前源缓存/列表,重新拉 provider 分类。 */
    fun selectProvider(provider: String) {
        if (provider == repository.currentProvider) return
        repository.selectProvider(provider)
        searchJob?.cancel()
        loadMoreJob?.cancel()
        detailsJob?.cancel()
        recoveryJob?.cancel()
        playbackPrefetchJob?.cancel()
        categoryRefreshJob?.cancel()
        categoryPrefetchJob?.cancel()
        categoryPrefetchInFlight.clear()
        categoryListCache.clear()
        playbackCache.clear()
        // 合集队列按 provider 存的:切源后旧队列作废,避免按错源的剧集顺序续播。
        collectionJob?.cancel()
        collectionItems = emptyList()
        collectionCurrentIndex = -1
        prefetchedPlaybackIds.clear()
        pendingAutoAdvanceFromId = null
        pendingCategoryId = null
        mutableState.update {
            MediaUiState(
                providers = it.providers,
                currentProvider = provider,
                loading = true,
            )
        }
        loadCategoriesAndSearch()
    }

    fun retry() {
        val current = mutableState.value
        if (current.selectedCategoryId == HomeContinueTabId) {
            refreshWatchHistory()
            return
        }
        if (current.items.isNotEmpty() && current.loadMoreError != null) {
            retryLoadMore()
            return
        }
        // 当 categories 为空时,意味着首次加载也失败了,需要从分类开始重试;
        // 否则仅重试当前 search,避免覆盖已经加载好的分类数据。
        if (current.categories.isEmpty()) {
            loadCategoriesAndSearch()
        } else {
            search(current.query)
        }
    }

    /**
     * 是否值得自动重试:网络 IO 错误(含 MediaApi 包装后的确定性诊断 IOException)
     * 与瞬时 5xx。业务错误(400/401 等非瞬时 ApiException)重试不会成功,直接展示。
     */
    private fun isAutoRetryable(error: Throwable?): Boolean {
        if (error == null) return false
        return error is IOException || (error is ApiException && error.isTransient)
    }

    fun back() {
        // 取消可能"迟到回写"的任务,否则:在播放页按 ↓(下一个)后立刻按 BACK,
        // back() 把 playing 清空(回到详情),但仍在跑的 detailsJob 完成后又把
        // playing 重新写成非空 → 用户被强行拽回播放页。这与"BACK 漏拦截"同类:
        // BACK 的效果被异步写默默撤销。同理清掉待续播标记,避免 loadMore 完成后
        // 触发自动续播再次跳回播放页。
        // back() 同时清 error:错误提示只在产生它的页面上有意义,返回上一页后不该
        // 把过期错误带到详情/首页(播放页切档失败的遮罩由 dismissPlaybackError 单独收起)。
        detailsJob?.cancel()
        recoveryJob?.cancel()
        resumeInfoJob?.cancel()
        playbackSession++
        pendingAutoAdvanceFromId = null
        val before = mutableState.value
        val wasPlaying = before.playing != null
        AppLog.i("Nav", "back from " + when {
            before.playing != null -> "player -> details"
            before.selected != null -> "details -> home"
            else -> "home"
        })
        mutableState.update {
            // 取消 detailsJob 后,其内部的 loading=false 清理可能不再执行(协程在
            // recoverPlayback 的退避 delay 中被取消)。BACK 已无在途加载需要等待,
            // 这里顺手把 loading 复位,避免返回详情/首页后卡在"正在加载/重试"提示上。
            when {
                it.playing != null -> it.copy(
                    playing = null,
                    loading = false,
                    recoveringPlayback = false,
                    switchingQuality = false,
                    error = null,
                    errorIsQualitySwitch = false,
                    failedQualityQn = 0,
                )
                it.selected != null -> it.copy(
                    selected = null,
                    loading = false,
                    recoveringPlayback = false,
                    switchingQuality = false,
                    error = null,
                    errorIsQualitySwitch = false,
                    failedQualityQn = 0,
                )
                else -> it
            }
        }
        // 从播放页回到详情:断点刚被 releasePlayer 写入,重新读取续播信息让「继续播放」提示准确。
        if (wasPlaying) refreshResumeInfo()
    }

    /**
     * 清除播放错误态,让 [MainActivity.renderPlayer] 用同一地址重建播放器重试。
     * 仅在播放页(无 details 信息可退,fallbackSelected 为 null)的错误 overlay 中使用。
     */
    fun dismissPlaybackError() {
        playbackRecoveryAttempts = 0
        mutableState.update {
            it.copy(error = null, errorIsQualitySwitch = false, failedQualityQn = 0)
        }
    }

    private fun loadCategoriesAndSearch(initialSilent: Boolean = false) {
        loadHomeJob?.cancel()
        loadHomeJob = viewModelScope.launch {
            val startedAtMs = System.currentTimeMillis()
            val deadlineAtMs = startedAtMs + HOME_FIRST_SCREEN_DEADLINE_MS
            // 首屏用聚合请求一次拿 providers + 分类(老盒子弱网省一个 RTT);
            // 聚合失败(旧服务端/网络)退回原有两次请求,行为与之前一致。
            // 分类加载失败自动重试:最多 MAX_HOME_AUTO_RETRIES 次(退避见
            // HOME_AUTO_RETRY_BACKOFF_MS),覆盖老盒子"开机 WiFi 未就绪 /
            // 网络闪断"的场景;重试期间用户切走则放弃,最终失败才落错误态。
            var attempt = 0
            while (true) {
                // categories 失败时不调 search()。避免:网络持续不通 →
                // categories 失败 + search(query="", null) 也 400 失败 →
                // 用户陷入"重试 → 失败 → 重试"的死循环。
                // 冷启动快照已在屏上时静默刷新:不闪加载态、失败保留快照。
                val silentRefresh = initialSilent || mutableState.value.isContentScreen
                val remainingMs = deadlineAtMs - System.currentTimeMillis()
                if (remainingMs <= 0) {
                    // 首屏预算耗尽:停手落错误态,留给网络恢复回调重试。
                    if (!silentRefresh) {
                        mutableState.update {
                            it.copy(
                                loading = false,
                                autoRetrying = false,
                                error = "加载超时，请检查网络后重试",
                            )
                        }
                    }
                    return@launch
                }
                mutableState.update {
                    if (silentRefresh) {
                        it.copy(loadMoreError = null)
                    } else {
                        it.copy(loading = true, loadMoreError = null, error = null, autoRetrying = false)
                    }
                }
                val categoriesResult = withTimeoutOrNull(remainingMs) {
                    if (attempt == 0) {
                    // 聚合请求:providers + 分类一次拿到;失败退回两次请求。
                    runCatchingCancellable { repository.bootstrap() }.fold(
                        onSuccess = { (providers, categories) ->
                            mutableState.update {
                                it.copy(providers = providers, currentProvider = repository.currentProvider)
                            }
                            Result.success(categories)
                        },
                        onFailure = { error ->
                            AppLog.w("Search", "load bootstrap failed: ${error.message}", error)
                            runCatchingCancellable { repository.providers() }
                                .onSuccess { providers ->
                                    mutableState.update {
                                        it.copy(providers = providers, currentProvider = repository.currentProvider)
                                    }
                                }
                                .onFailure { e ->
                                    AppLog.w("Search", "load providers failed: ${e.message}", e)
                                }
                            runCatchingCancellable { repository.categories() }
                        },
                    )
                    } else {
                        // 重试时只重拉分类(providers/凭证已在首轮处理)。
                        runCatchingCancellable { repository.categories() }
                    }
                }
                if (categoriesResult == null) {
                    // 首屏预算耗尽:在飞请求已被 withTimeoutOrNull 取消
                    //(MediaApi invokeOnCancellation → OkHttp call.cancel())。
                    AppLog.w(
                        "Search",
                        "home first screen deadline hit after " +
                            (System.currentTimeMillis() - startedAtMs) + "ms",
                    )
                    if (silentRefresh) return@launch
                    mutableState.update {
                        it.copy(
                            loading = false,
                            autoRetrying = false,
                            error = "加载超时，请检查网络后重试",
                        )
                    }
                    return@launch
                }
                val categories = categoriesResult.getOrNull()
                if (categories != null) {
                    AppLog.i(
                        "Perf",
                        "legacy home categories ready in ${System.currentTimeMillis() - startedAtMs}ms " +
                            "(categories=${categories.size}, silent=$silentRefresh)",
                    )
                    // categories 拿到了,确定默认选中:
                    //   - 若之前已选 ID 仍存在,沿用(用户切了 chip 又触发 retry 不会被重置)
                    //   - 否则落到列表首项
                    mutableState.update { current ->
                        val validId = current.selectedCategoryId
                            ?.takeIf { id -> categories.any { it.id == id } }
                        val nextId = validId ?: categories.firstOrNull()?.id
                        current.copy(
                            categories = categories,
                            selectedCategoryId = if (silentRefresh || current.isContentScreen) {
                                current.selectedCategoryId
                            } else {
                                nextId
                            },
                        )
                    }
                    // 同一首屏总预算:分类阶段剩多少时间,首屏视频请求就剩多少,
                    // 不再让 search 内部重试把"最多约 20s"拖成数分钟。
                    search(mutableState.value.query, silent = silentRefresh, deadlineAtMs = deadlineAtMs)
                    return@launch
                }
                val error = categoriesResult.exceptionOrNull()
                if (silentRefresh) {
                    AppLog.w(
                        "Search",
                        "silent category refresh failed: ${error?.message}",
                        error,
                    )
                    return@launch
                }
                if (attempt >= MAX_HOME_AUTO_RETRIES || !isAutoRetryable(error)) {
                    mutableState.update {
                        it.copy(
                            loading = false,
                            autoRetrying = false,
                            error = error?.message ?: "加载分类失败",
                        )
                    }
                    return@launch
                }
                if (System.currentTimeMillis() >= deadlineAtMs) {
                    // 还没到重试次数上限,但首屏预算已耗尽:停止重试,给用户确定结论。
                    AppLog.w("Search", "home first screen deadline reached, stop auto retry (attempt=$attempt)")
                    mutableState.update {
                        it.copy(
                            loading = false,
                            autoRetrying = false,
                            error = "加载超时，请检查网络后重试",
                        )
                    }
                    return@launch
                }
                attempt++
                val backoff = HOME_AUTO_RETRY_BACKOFF_MS[attempt - 1]
                AppLog.w(
                    "Search",
                    "categories load failed, auto retry $attempt/$MAX_HOME_AUTO_RETRIES in ${backoff}ms: ${error?.message}",
                    error,
                )
                mutableState.update {
                    it.copy(
                        loading = false,
                        error = error?.message ?: "加载分类失败",
                        autoRetrying = true,
                    )
                }
                delay(backoff)
            }
        }
    }

    private val MediaUiState.isContentScreen: Boolean
        get() = selected != null || playing != null

    private fun VideoSummary.toPlaybackFailureDetails(failedOption: PlaybackOption?): VideoDetails {
        return VideoDetails(
            id = id,
            title = title,
            description = description,
            thumbnailUrl = thumbnailUrl,
            thumbnailUrlLarge = thumbnailUrlLarge ?: thumbnailUrl,
            durationSeconds = durationSeconds,
            playbackOptions = listOfNotNull(failedOption),
        )
    }
}

private const val PageSize = 18

// 分类缓存有效期:10 分钟内再次进入同一分类直接用缓存,不触发任何网络请求;
// 超过则在后台静默刷新缓存(不阻塞、不改动当前界面)。
private const val CategoryCacheTtlMs = 10 * 60 * 1000L

// 播放地址预取:只预取前 N 条(用户不会逐一点开全部可见项),并发限到 M。
// 每个 playbackOptions 是 3 个串行网络调用;无限制并发会在长列表上打满网络/内存。
// 浏览列表预取条数:每条解析成功后还会预取首段媒体(头部 768KB + 尾部 2MB≈2.8MB),
// 旧值 4 条 ≈ 11MB/屏,弱网会与首屏/缩略图抢带宽、挤磁盘缓存;降到 2 条(只够
// "下一两个可能点开的视频"),媒体预取只对第一条做(见 prefetchVisiblePlayback)。
private const val MAX_PREFETCH = 2
private const val PREFETCH_CONCURRENCY = 2

// 内存缓存上限:长时间浏览多分类/多视频后防止纯 Java 对象无限累积,
// 低堆(老盒子常见 128MB 堆)场景下避免 OOM。超限按插入顺序淘汰最旧条目。
private const val MaxCategoryCacheEntries = 24
private const val MaxPlaybackCacheEntries = 32

// 播放地址缓存有效期:5 分钟(与新版 PlaybackPrefetcher.TTL_MS 同口径)。
// 直链签名过期后复用只会反复播放失败;过期条目在使用时清除并重新解析。
private const val PlaybackCacheTtlMs = 5 * 60 * 1000L
private const val MaxPrefetchedIds = 128


// 首页分类加载失败自动重试:最多额外重试 MAX_HOME_AUTO_RETRIES 次,
// 退避 2s/4s/8s。老 TV 盒子开机时 WiFi/路由未就绪很常见,单次失败直接
// 弹错误卡住首页体验差;重试期 UI 显示"自动重试中",耗尽后才落手动重试。
private const val MAX_HOME_AUTO_RETRIES = 3
private val HOME_AUTO_RETRY_BACKOFF_MS = longArrayOf(2_000L, 4_000L, 8_000L)

// 首屏总预算:MediaApi 单请求自带 2 次重试(15s 超时,最坏 ~47s),再叠加
// bootstrap 回退链(providers/categories 多次请求)与首页 3 轮自动重试,
// 服务端不可达时用户可能盯着"自动重试中"好几分钟(审计实测上限可达数分钟)。
// 这里给首屏一个硬上限:超出立即落错误态并停手,之后靠网络恢复回调
// (MainActivity.registerNetworkRestore)自动重试,不让用户干等。
private const val HOME_FIRST_SCREEN_DEADLINE_MS = 20_000L

// 分类切换 / 关键词搜索失败自动重试:2 次,退避 2s/4s(比首页少,
// 因为切分类是用户主动操作,等待感知更强)。
private const val MAX_SEARCH_AUTO_RETRIES = 2
private val SEARCH_AUTO_RETRY_BACKOFF_MS = longArrayOf(2_000L, 4_000L)

class MediaViewModelFactory(
    private val repository: MediaRepositoryApi,
    private val appContext: android.content.Context? = null,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return MediaViewModel(repository, appContext) as T
    }
}
