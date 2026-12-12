package com.example.mediacenter.ui.player

import androidx.activity.compose.BackHandler
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import com.example.mediacenter.ui.TvNavigationPolicy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.mediacenter.data.PlaybackPositionStore
import com.example.mediacenter.log.AppLog
import com.example.mediacenter.data.PlaybackResult
import com.example.mediacenter.data.WatchHistory
import com.example.mediacenter.data.playbackStorageKey
import com.example.mediacenter.player.PlaybackBandwidth
import com.example.mediacenter.player.PlaybackMediaCache
import com.example.mediacenter.player.PlaybackMediaSourceFactory
import com.example.mediacenter.player.PlaybackServiceKeepAlive
import com.example.mediacenter.ui.components.ErrorView
import com.example.mediacenter.ui.components.LoadingIndicator
import com.example.mediacenter.ui.theme.BackgroundDark
import com.example.mediacenter.util.BackgroundWork
import com.example.mediacenter.util.NetworkRestoreEffect
import com.example.mediacenter.util.formatDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PlayerContent(
    videoId: String,
    videoTitle: String,
    // 首帧绘制前的封面:YouTube 冷解析/换源时不再长时间纯黑;
    // 首帧渲染后(onRenderedFirstFrame)淡出,不遮挡已出画的视频。
    posterUrl: String?,
    playbackResult: PlaybackResult,
    collection: PlaybackCollection?,
    overlayError: String?,
    // 切清晰度/换分P 时 ViewModel 会保留旧结果并置 isLoading:播放器不中断,
    // 但必须给用户"正在切换"的明确反馈,否则会以为遥控器失灵。
    isLoading: Boolean,
    onSelectQuality: (Int) -> Unit,
    // 自适应清晰度采样回调(带宽估计 Kbit/s,缓冲深度 ms),由顺畅播放采样循环驱动。
    onBandwidthSample: (Long, Long, Boolean) -> Unit,
    onSelectPage: (Int) -> Unit,
    onRetryResolve: () -> Unit,
    // 连续播放失败时尝试降一档清晰度,返回是否已切换(见 PlayerViewModel)。
    onQualityFallback: () -> Boolean,
    onBack: () -> Unit,
    // 片尾自动连播:多P下一页优先,其次是合集队列的下一集(由 PlayerScreen 计算)
    hasAutoNext: Boolean,
    onAutoNext: () -> Unit,
    // 遥控器 ↑/↓ 手动切集
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    val context = LocalContext.current
    // 当前流:YouTube 的选项带 mimeType(HLS m3u8 无扩展名,必须显式声明
    // 才能命中 HLS 媒体源;progressive mp4 靠 URL 推断也可,统一带上最稳)。
    val stream = playbackResult.options.first()
    var showControls by remember { mutableStateOf(true) }
    var showOptions by remember { mutableStateOf(false) }
    var playerError by remember { mutableStateOf<String?>(null) }
    // 快进快退 HUD 状态:声明在 BackHandler 之前,BACK 收起信息层时一并清理,
    // 否则 Seek HUD 会在控制层收起后继续残留到超时。
    var seekHudVisible by remember { mutableStateOf(false) }
    var seekHudDeltaMs by remember { mutableLongStateOf(0L) }
    var seekHudTargetMs by remember { mutableLongStateOf(0L) }
    var consecutiveSeekCount by remember { mutableIntStateOf(0) }
    var seekHudJob by remember { mutableStateOf<Job?>(null) }
    // 缓冲中提示：卡顿不再表现为“画面冻住不知道在干嘛”
    var isBuffering by remember { mutableStateOf(false) }
    // 首帧封面:进入播放页的首次加载显示,首帧渲染后淡出。
    var showPoster by remember { mutableStateOf(posterUrl != null) }
    // 合集无缝切集/换集时新封面到达:重新盖住旧画面,首帧渲染后再淡出。
    LaunchedEffect(posterUrl) {
        if (posterUrl != null) showPoster = true
    }
    // 最近一次遥控器按键时间：控制条显示期间有任何操作都重置自动隐藏计时
    var lastInteractionMs by remember { mutableLongStateOf(0L) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    // 重试计数:URL 未变(签名地址相同)时也能强制重走加载流程
    var loadEpoch by remember { mutableIntStateOf(0) }
    // 续播标志:新流 READY 后尝试恢复断点续播(真实位置在 READY 时读取,此时才有时长)
    var shouldResume by remember { mutableStateOf(false) }
    // 换源保进度:重载前捕获的精确播放位置(内存传递,不受 PlaybackPositionStore
    // 的 30s 下限/5s 持久化粒度限制)。同分P内换清晰度/播放错误重试时携位续播;
    // 跨分P是不同内容,位置必须清零。READY 后无条件 seekTo 该值。
    var pendingSeekMs by remember { mutableLongStateOf(0L) }
    // 上次加载流所属的视频/分P,用于判定"换清晰度"、"换分P"与"合集切集"
    var lastPage by remember { mutableIntStateOf(playbackResult.pages.currentPage) }
    var lastVideoId by remember { mutableStateOf(videoId) }
    // 控制条隐藏时承接遥控器焦点:全局按键始终由播放器根节点处理，
    // 控制层只做信息展示，不抢焦点。
    val playerFocus = remember { FocusRequester() }
    // 多P视频的分P位置不能跨流恢复,只在单P视频上启用断点续播
    val canResume = playbackResult.pages.totalPages <= 1
    // 播放错误自动重试:签名地址过期/网络抖动最常见,首次错误自动重载一次
    // (loadEpoch 驱动,同分P携位续播);再错才显示错误层交手动重试,防无限
    // 循环。READY 即播放成功,重置计数。
    var playerAutoRetries by remember { mutableIntStateOf(0) }
    // 自动恢复总预算:单档重载 + 逐档降清晰度可能循环很久(每档内部还有重试),
    // 弱网/坏流下会让用户长时间盯着无文案转圈。超出预算直接展示错误层,
    // 交还用户手动重试(重试会强制重新解析,见 PlayerViewModel.resolvePlayback)。
    var recoveryAttempts by remember { mutableIntStateOf(0) }
    var recoveryStartedAtMs by remember { mutableLongStateOf(0L) }
    // 自动恢复期间的文案,避免"画面冻住但没有任何提示"。
    var recoveryNotice by remember { mutableStateOf<String?>(null) }
    // 每个流(换P/换清晰度)只允许触发一次自动连播,避免 ENDED 重复回调导致连跳。
    var autoNextTriggered by remember { mutableStateOf(false) }
    val currentHasAutoNext by rememberUpdatedState(hasAutoNext)
    val currentOnAutoNext by rememberUpdatedState(onAutoNext)
    val currentOnQualityFallback by rememberUpdatedState(onQualityFallback)
    val currentOnBandwidthSample by rememberUpdatedState(onBandwidthSample)
    // READY 回调里的断点读取(SP + JSON 解码)经它移到 IO 线程执行
    val scope = rememberCoroutineScope()
    // 起播耗时埋点(阶段4 优化依据):从进入播放页/切换流到首帧渲染。
    // 每换一个流(视频/分P/清晰度/重试)重新计时,只记录一次首帧。
    val streamStartedAtMs = remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    var firstFrameLogged by remember { mutableStateOf(false) }
    var streamReadyLogged by remember { mutableStateOf(false) }
    // 换视频/分P/清晰度/重试重载时重置起播计时(stream.url 变化即换流)。
    LaunchedEffect(videoId, playbackResult.pages.currentPage, loadEpoch, stream.url) {
        streamStartedAtMs.longValue = android.os.SystemClock.elapsedRealtime()
        firstFrameLogged = false
        streamReadyLogged = false
    }

    // 与 PlaybackService 里的播放器异步建立 MediaController 连接。
    // 系统媒体栏/通知/媒体键由服务端 MediaSession 承载,页面只负责驱动。
    // 连接失败自动重试(最多 MAX_CONTROLLER_ATTEMPTS 次,间隔 2s),
    // 覆盖服务启动竞态/瞬时故障,避免用户只能返回重进。
    val controllerState = rememberPlaybackController(context)
    val controller = controllerState.controller
    // 最近一次 Up/Down 切集时间：遥控器长按方向键会连发 KeyDown，
    // 不做节流会在几百毫秒内连跳好几集（老人误按率更高）。
    var lastEpisodeSwitchMs by remember { mutableLongStateOf(0L) }
    // BACK 先收起控制条,再退播放页(标准视频播放器行为);收起状态由
    // PlayerScreen 的 BackHandler 兜底退出。Compose 中后注册的可用
    // BackHandler 优先,故此处注册即获得优先级。
    // 错误层(playerError 全屏 / overlayError 盖层)替换了控制条渲染,此时
    // 收起控制条无任何视觉反馈:禁用本 handler,BACK 直接走兜底退出。
    // 组件连接失败(controllerState.failed)与连接中(controller == null)同理:
    // 这两个早退分支根本不渲染控制条,否则第一次 BACK 会被吞掉、没有任何反应。
    BackHandler(
        enabled = (showControls || seekHudVisible) && playerError == null && overlayError == null &&
            !controllerState.failed && controller != null,
    ) {
        showControls = false
        seekHudVisible = false
        seekHudJob?.cancel()
        consecutiveSeekCount = 0
        seekHudDeltaMs = 0L
        seekHudTargetMs = 0L
    }

    var isPlaying by remember { mutableStateOf(false) }
    // listener 与页面级 onDispose 在 remember/DisposableEffect 中跨组合存活,
    // 直接捕获 controller 会永远拿到首次组合的 null。用 State 读取最新实例。
    val currentController by rememberUpdatedState(controller)
    // listener 跨组合存活:埋点字段也必须读最新值,否则切集/换源后日志会带上旧视频。
    val currentVideoId by rememberUpdatedState(videoId)
    val currentPlaybackPage by rememberUpdatedState(playbackResult.pages.currentPage)
    val currentLoadEpoch by rememberUpdatedState(loadEpoch)
    // 播放器 listener 必须先于加载流程注册:本地/强缓存流极快 READY 时也不会错过
    // 断点续播 seek。恢复位置在 READY 回调里读取,此时才拿得到真实时长做"已看完"过滤。
    val playerListener = remember {
        object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            // 首帧已出画:封面层淡出(Media3 精确回调,不会盖住已出画的视频)。
            override fun onRenderedFirstFrame() {
                showPoster = false
                if (!firstFrameLogged) {
                    firstFrameLogged = true
                    AppLog.i(
                        "Perf",
                        "player first frame in " +
                            "${android.os.SystemClock.elapsedRealtime() - streamStartedAtMs.longValue}ms " +
                            "(videoId=$currentVideoId, page=$currentPlaybackPage, epoch=$currentLoadEpoch)",
                    )
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_ENDED && currentHasAutoNext && !autoNextTriggered) {
                    autoNextTriggered = true
                    currentOnAutoNext()
                }
                if (state == Player.STATE_READY) {
                    if (!streamReadyLogged) {
                        streamReadyLogged = true
                        AppLog.i(
                            "Perf",
                            "player stream ready in " +
                                "${android.os.SystemClock.elapsedRealtime() - streamStartedAtMs.longValue}ms " +
                                "(videoId=$currentVideoId, page=$currentPlaybackPage, epoch=$currentLoadEpoch)",
                        )
                    }
                    // 播放成功:自动重试预算重置
                    playerAutoRetries = 0
                    if (pendingSeekMs > 0L) {
                        // 换源保进度:精确接续优先于断点续播(多P视频换清晰度也走这里)
                        val target = pendingSeekMs
                        pendingSeekMs = 0L
                        currentController?.seekTo(target)
                    } else if (shouldResume) {
                        shouldResume = false
                        val durationMs = currentController?.duration?.coerceAtLeast(0L) ?: 0L
                        // 断点读取含 SharedPreferences + JSON 解码,READY 回调在主线程;
                        // 移 IO 读后回主线程 seek(DetailScreen 同款模式)。页面已退出时
                        // controller 已释放,seekTo 的异常吞掉即可。
                        scope.launch {
                            val seekTo = withContext(Dispatchers.IO) {
                                PlaybackPositionStore.resumePosition(context, videoId, durationMs)
                            }
                            if (seekTo > 0) runCatching { currentController?.seekTo(seekTo) }
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (recoveryStartedAtMs == 0L) recoveryStartedAtMs = now
                recoveryAttempts++
                if (recoveryAttempts > MAX_AUTO_RECOVERY_ATTEMPTS ||
                    now - recoveryStartedAtMs > AUTO_RECOVERY_BUDGET_MS
                ) {
                    // 预算耗尽:不再静默循环,直接展示错误层(用户可按重试强制重新解析)。
                    AppLog.w("Player", "auto recovery budget exhausted (attempts=$recoveryAttempts)")
                    recoveryNotice = null
                    playerError = friendlyPlaybackError(error)
                    return
                }
                if (playerAutoRetries < 1) {
                    // 首次错误自动重载一次:loadEpoch 驱动加载 effect 重走,
                    // 同分P携位续播;playerError 由加载 effect 清空。
                    playerAutoRetries++
                    loadEpoch++
                    recoveryNotice = "网络不稳定，正在重试…"
                    return
                }
                // 重载后仍失败:先尝试降一档清晰度(弱网/高码率最常见的恢复手段),
                // 成功切换则重置单档重试预算;没有更低档才展示错误层。
                if (currentOnQualityFallback()) {
                    playerAutoRetries = 0
                    playerError = null
                    recoveryNotice = "播放失败，正在尝试更低清晰度…"
                    return
                }
                recoveryNotice = null
                playerError = friendlyPlaybackError(error)
            }
        }
    }
    // 换流/换P后重新允许自动连播;同一流内 ENDED 只触发一次。
    LaunchedEffect(stream, playbackResult.pages.currentPage) {
        autoNextTriggered = false
        // 换流/换分P是新的播放尝试:恢复预算重新计算。
        recoveryAttempts = 0
        recoveryStartedAtMs = 0L
        recoveryNotice = null
    }
    // 连续稳定播放 10s 才算恢复成功并重置预算:只按 READY 重置会让
    // 「就绪即失败」的流无限循环(READY→错误→READY…)。
    LaunchedEffect(isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        delay(10_000)
        recoveryAttempts = 0
        recoveryStartedAtMs = 0L
        recoveryNotice = null
    }
    // 自适应清晰度采样:播放顺畅(isPlaying 即 READY + playWhenReady 且已出画)时
    // 每 8s 把带宽估计与缓冲深度交给 ViewModel 决策升/降档。带宽估计经
    // PlaybackBandwidth 同进程桥读取(MediaController 没有 bandwidthMeter)。
    // BUFFERING/ENDED/暂停/出错都会让 isPlaying 变 false,effect 自动取消即停采样;
    // 页面退出时协程取消,不泄漏。
    LaunchedEffect(controller) {
        // 采样循环跟着 controller 走,而不是「正在播放」:弱网大部分时间在 BUFFERING,
        // 只在 isPlaying 时采样会让带宽估计永远是 0,起播自适应永远不触发。
        // 是否允许调档由 canSwitch(READY + playWhenReady)决定。
        while (true) {
            delay(BANDWIDTH_SAMPLE_INTERVAL_MS)
            val c = currentController ?: continue
            if (!c.playWhenReady) continue
            if (c.playbackState == Player.STATE_IDLE || c.playbackState == Player.STATE_ENDED) continue
            val estimateKbps = PlaybackBandwidth.estimateKbps()
            if (estimateKbps <= 0) continue
            val canSwitch = c.playbackState == Player.STATE_READY && c.playWhenReady
            currentOnBandwidthSample(
                estimateKbps,
                (c.bufferedPosition - c.currentPosition).coerceAtLeast(0L),
                canSwitch,
            )
        }
    }

    // 合集队列是并行网络请求,极短视频可能在队列到达前就播完:队列晚到时
    // 如果播放器已处于 ENDED,补触发一次(否则用户停在最后一帧没有下一步)。
    LaunchedEffect(hasAutoNext, controller) {
        if (hasAutoNext && !autoNextTriggered && currentController?.playbackState == Player.STATE_ENDED) {
            autoNextTriggered = true
            onAutoNext()
        }
    }

    // 播放器参数要"随时读到最新值":分P切换只改 playbackResult,不会重建
    // 这个 effect;若闭包直接捕获参数,退出时会把位置写到首P的 key、并把
    // 首P的页码写进观看历史。
    val latestPlaybackResult by rememberUpdatedState(playbackResult)

    // listener 挂载/摘除只跟随 controller 实例。**必须捕获 c 而不是在
    // onDispose 里读 controller**:controller 由 null 变为实例时,旧 effect
    // 的 onDispose 会先执行,此时读 controller 拿到的是刚连上的新实例,
    // 会把它直接 release 掉(整个播放链路随之中断)。
    DisposableEffect(controller) {
        val c = controller
        c?.addListener(playerListener)
        // 播放页重新挂载/连上 controller:取消上一条"退出后延迟停止"任务,
        // 让 20s 保活窗口内快速回到播放页时复用同一个播放服务。
        PlaybackServiceKeepAlive.onPlayerPageAttached()
        onDispose {
            c?.removeListener(playerListener)
            // 实例被替换(非退出)时释放旧 controller;退出路径由下面的
            // Unit effect 统一保存位置并释放当前实例。
            if (c != null && c !== controller) {
                runCatching { c.release() }
            }
        }
    }

    // 页面级收尾:只在离开播放页时执行一次(Unit 不随 controller/分页变化)。
    // 用 rememberUpdatedState 读"当前集":合集无缝切集后这里必须保存新集的进度,
    // 直接捕获参数会永远写回进入播放页时的第一集。
    val latestVideoId by rememberUpdatedState(videoId)
    DisposableEffect(Unit) {
        onDispose {
            // 退出播放页前保存位置,保证"播放中途返回"也能续播。
            // 多P视频按页隔离存储(key 带 #pN),各页位置互不覆盖。
            val c = currentController
            val posMs = c?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val durMs = c?.duration?.coerceAtLeast(0L) ?: 0L
            val pagesInfo = latestPlaybackResult.pages
            // 退出保存含 SharedPreferences + JSON 编解码,不能在主线程做(低端盒子会掉帧);
            // 用应用级 IO 作用域:onDispose 处 rememberCoroutineScope 已随页面取消。
            val saveVideoId = latestVideoId
            BackgroundWork.scope.launch {
                PlaybackPositionStore.save(context, playbackStorageKey(saveVideoId, pagesInfo.currentPage), posMs)
                // 回写观看历史(继续观看行):看完(距结尾不足 15s)的条目会被移除;
                // 多P回写绝对位置(前面各页时长累加)+ 最后观看页,继续观看点击后直达该页
                val offsetSec = pagesInfo.pageDurations.take(pagesInfo.currentPage).sum()
                val totalPageSec = pagesInfo.pageDurations.sum()
                WatchHistory.updatePosition(
                    context,
                    saveVideoId,
                    offsetSec + posMs / 1000,
                    if (totalPageSec > 0) totalPageSec else durMs / 1000,
                    page = pagesInfo.currentPage,
                )
            }
            // 退出播放页:先暂停(保活期间不能后台出声),释放 controller,
            // 播放服务保留 20s——快速回进同一视频可省掉服务/播放器重建。
            runCatching { currentController?.pause() }
            controllerState.release()
            PlaybackServiceKeepAlive.scheduleStop(context)
        }
    }

    // stream 变化(切清晰度/分P)或重试时加载流;controller 连接成功后才会真正执行
    LaunchedEffect(controller, stream, loadEpoch) {
        val c = controller ?: return@LaunchedEffect
        // 起播优先:取消仍在进行的首段预取,避免与播放器抢带宽(已落盘的缓存保留)。
        PlaybackMediaCache.cancelPrefetches()
        playerError = null
        // 换源保进度:同分P重载前捕获精确位置;stop 后位置归零,捕获值经
        // pendingSeekMs 传递到 READY 回调。首次加载时 controller 位置为 0,
        // 走原有断点续播流程;跨分P强制归零(不同内容不能携位)。
        // 合集无缝切集:换了视频必须当作"跨内容"处理,位置清零(不能把上一集
        // 的播放位置 seek 到下一集);同视频换清晰度/换分P才考虑携位。
        val sameVideo = videoId == lastVideoId
        lastVideoId = videoId
        val samePage = sameVideo && playbackResult.pages.currentPage == lastPage
        lastPage = playbackResult.pages.currentPage
        val captured = if (samePage) {
            runCatching { c.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        } else {
            0L
        }
        pendingSeekMs = when {
            captured > 0L -> captured
            samePage -> pendingSeekMs
            else -> {
                // 跨分P:恢复目标页的持久化断点(此前多P换页完全不恢复)。
                // 时长未知,不做"已看完"过滤;无记录时为 0,等同全新开始。
                // SP 首次访问会同步加载 XML,与 DetailScreen 同口径移 IO 线程读。
                val pageKey = playbackStorageKey(videoId, playbackResult.pages.currentPage)
                withContext(Dispatchers.IO) {
                    PlaybackPositionStore.resumePosition(context, pageKey)
                }
            }
        }
        // 多P按页直达(继续观看)首次加载:同分P场景下 captured 与 pendingSeek
        // 均为 0,这里补读目标页的持久化断点(首页 key 即原 videoId),否则打开
        // 即在页首,与"上次看到第 N 页 X 分"的详情页提示不一致
        if (!canResume && pendingSeekMs <= 0L) {
            val stored = withContext(Dispatchers.IO) {
                PlaybackPositionStore.resumePosition(
                    context,
                    playbackStorageKey(videoId, playbackResult.pages.currentPage),
                )
            }
            if (stored > 0L) pendingSeekMs = stored
        }
        // 单P视频:无精确接续位置时,新流 READY 后尝试恢复断点续播
        shouldResume = canResume && pendingSeekMs <= 0L
        c.stop()
        c.clearMediaItems()
        val item = MediaItem.Builder()
            .setUri(stream.url)
            .apply { stream.mimeType?.let { setMimeType(it) } }
            .apply {
                // 音轨分离(YouTube 1080P+)与多段 durl(B 站老视频)所需的额外
                // 地址经 extras 传给 PlaybackService,由 PlaybackMediaSourceFactory
                // 在本地合成 Merging/Concatenating MediaSource
                // (MediaController 不支持直接传 MediaSource)。
                val extras = Bundle()
                stream.audioUrl?.takeIf { it.isNotBlank() }?.let { audioUrl ->
                    extras.putString(PlaybackMediaSourceFactory.EXTRA_AUDIO_URL, audioUrl)
                    stream.audioMimeType?.takeIf { it.isNotBlank() }?.let {
                        extras.putString(PlaybackMediaSourceFactory.EXTRA_AUDIO_MIME, it)
                    }
                }
                stream.segments?.takeIf { it.size > 1 }?.let { segments ->
                    extras.putStringArrayList(
                        PlaybackMediaSourceFactory.EXTRA_SEGMENTS,
                        ArrayList(segments),
                    )
                }
                if (extras.size() > 0) {
                    setMediaMetadata(MediaMetadata.Builder().setExtras(extras).build())
                }
            }
            .build()
        c.setMediaItem(item)
        c.prepare()
        AppLog.i(
            "Perf",
            "player prepared in " +
                "${android.os.SystemClock.elapsedRealtime() - streamStartedAtMs.longValue}ms " +
                "(videoId=$videoId, page=${playbackResult.pages.currentPage}, epoch=$loadEpoch)",
        )
        c.play()
    }

    // 解析失败(切清晰度/分P)时暂停旧流,避免覆盖层下声音继续;
    // 重试成功(overlayError 清空)后若 url 未变(加载 effect 不重启,极端情况
    // 下签名地址相同),显式恢复播放,避免视频停在暂停态无任何提示。
    LaunchedEffect(overlayError, controller) {
        if (overlayError != null) {
            currentController?.pause()
        } else if (currentController?.playbackState == Player.STATE_READY) {
            currentController?.play()
        }
    }

    // 进度轮询;播放中每 5 秒持久化一次,崩溃/杀进程也能恢复。
    // 暂停且控制条隐藏时完全停止轮询;暂停但控制条可见时只在最后交互后的
    // 短窗口内继续刷新——否则遥控器按键 seek 后进度条/时间纹丝不动,用户
    // 得不到反馈。窗口结束后停止:暂停时位置只在 seek 时变化,而 seek 会
    // 刷新 lastInteractionMs 并重启本 effect,所以不会漏掉任何一次变化,
    // 也不会让"暂停后走开"的电视以 2Hz 无限重组。
    // 覆盖层隐藏且播放中时跳过 positionMs/durationMs 写入:这两个状态只被覆盖层消费,
    // 隐藏时无读者,写了也是无效开销(持久化照常,崩溃恢复不依赖 UI 可见)。
    // 换分P必须重启轮询:playbackResult 捕获进协程,不重启则换页后仍按旧页
    // 持久化(key 带旧 #pN),恢复位置错乱。
    LaunchedEffect(
        isPlaying,
        showControls,
        playbackResult.pages.currentPage,
        controller,
        lastInteractionMs,
    ) {
        if (!isPlaying && !showControls) {
            // 暂停瞬间刷一次位置 + 时长用于下次显示，之后不再轮询。
            positionMs = currentController?.currentPosition?.coerceAtLeast(0L) ?: 0L
            durationMs = currentController?.duration?.coerceAtLeast(0L) ?: 0L
            return@LaunchedEffect
        }
        var tick = 0
        while (true) {
            val pos = currentController?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val dur = currentController?.duration?.coerceAtLeast(0L) ?: 0L
            if (showControls) {
                positionMs = pos
                durationMs = dur
            }
            tick++
            if (isPlaying && tick % 10 == 0) {
                // 与退出保存/恢复加载同一 key(多P带 #pN 页码):裸 videoId 会把
                // 当前页位置写进首页 key,不带页码重进时按首页时长错误 seek。
                // 写盘移出主线程:轮询在 Main 调度器上,同步 SP 写入会掉帧。
                withContext(Dispatchers.IO) {
                    PlaybackPositionStore.save(
                        context,
                        playbackStorageKey(videoId, playbackResult.pages.currentPage),
                        pos,
                    )
                }
            }
            // 每 30s 同步一次"继续观看"行:进程被杀时退出回写不会执行,
            // 只靠退出保存会让首页进度长期停在打开播放页之前的状态。
            if (isPlaying && tick % 60 == 0) {
                val pages = playbackResult.pages
                val offsetSec = pages.pageDurations.take(pages.currentPage).sum()
                val totalSec = pages.pageDurations.sum()
                withContext(Dispatchers.IO) {
                    WatchHistory.updatePosition(
                        context,
                        videoId,
                        offsetSec + pos / 1000,
                        if (totalSec > 0) totalSec else (dur / 1000),
                        page = pages.currentPage,
                    )
                }
            }
            // 暂停且最后一次遥控器操作已过刷新窗口:位置不会再变,停止轮询,
            // 避免暂停后无人观看时仍持续 2Hz 重组整个播放页。
            if (!isPlaying && android.os.SystemClock.elapsedRealtime() - lastInteractionMs > PAUSED_REFRESH_WINDOW_MS) {
                break
            }
            delay(500)
        }
    }

    PlayerAudioFocus(controller)
    PlayerNotificationPermission()

    // 播放中自动隐藏控制条；显示期间任何按键(浏览分P/清晰度等)都会通过
    // lastInteractionMs 重启本 effect，重新计满 4s——不会在操作中途突然消失。
    LaunchedEffect(showControls, isPlaying, lastInteractionMs, showOptions) {
        if (showControls && isPlaying && !showOptions) {
            delay(AUTO_HIDE_DELAY_MS)
            showControls = false
        }
    }
    // 焦点只交给播放器根节点：控制层没有可聚焦的播放/快进按钮，方向键
    // 始终是全局操作，不会出现"先移动焦点再按 OK"的多余步骤。
    LaunchedEffect(controller, overlayError, playerError) {
        if (controller == null || overlayError != null || playerError != null) return@LaunchedEffect
        runCatching { playerFocus.requestFocus() }
    }
    // 从系统设置/通知侧栏返回时 Activity 会 resume，但 controller 没变，
    // 上面的 effect 不会重跑；如果不重新拿回焦点，遥控器会整体失灵。
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, controller) {
        if (controller == null) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            runCatching { playerFocus.requestFocus() }
        }
    }

    // 断网恢复:播放错误源于网络时,网络可用后自动重试一次(解析 + 重新加载)。
    // 清晰度/分P切换解析失败(overlayError)同样走解析重试,否则网络恢复后
    // 用户还要自己按一次重试。
    NetworkRestoreEffect(onRestored = {
        if (playerError != null) {
            playerError = null
            loadEpoch++
            onRetryResolve()
        } else if (overlayError != null) {
            onRetryResolve()
        }
    })

    // 服务连接失败 / 未就绪时给出明确反馈
    if (controllerState.failed) {
        ErrorView(
            message = "播放组件启动失败",
            autoFocusRetry = true,
            onRetry = controllerState.retry,
            modifier = Modifier.fillMaxSize(),
        )
        return
    }
    if (controller == null) {
        LoadingIndicator()
        return
    }

    if (playerError != null) {
        // 错误层叠在画面上,需要压暗底图才能读清文案
        Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.78f))) {
            ErrorView(
                message = playerError!!,
                autoFocusRetry = true,
                onRetry = {
                    playerError = null
                    loadEpoch++
                    onRetryResolve()
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        return
    }

    val hasOptions = playbackResult.pages.totalPages > 1 ||
        playbackResult.availableQualities.size > 1
    // OK 长按：部分 Android TV 遥控器的 MENU 键会被系统拦截去开通知/设置，
    // 长按 OK 是所有遥控器都有的可靠入口。短按抬起时切播放/暂停。
    var okHeld by remember { mutableStateOf(false) }
    var okLongConsumed by remember { mutableStateOf(false) }
    var okLongJob by remember { mutableStateOf<Job?>(null) }
    var lastSeekTimeMs by remember { mutableLongStateOf(0L) }
    var lastSeekDirection by remember { mutableIntStateOf(0) }

    // 交互/节流计时一律用单调时钟 elapsedRealtime:墙钟会因 NTP 校时/时区跳变,
    // 跳变时自动隐藏与节流窗口会瞬间失效或长时间不触发。
    fun revealControls() {
        showControls = true
        lastInteractionMs = android.os.SystemClock.elapsedRealtime()
    }

    fun performSeek(forward: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        val currentPos = controller.currentPosition.coerceAtLeast(0L)
        val duration = controller.duration.coerceAtLeast(0L)
        val result = SeekStepCalculator.calculateStep(
            forward = forward,
            nowMs = now,
            currentPosMs = currentPos,
            durationMs = duration,
            lastSeekTimeMs = lastSeekTimeMs,
            lastSeekDirection = lastSeekDirection,
            prevConsecutiveCount = consecutiveSeekCount,
            prevAccumulatedDeltaMs = seekHudDeltaMs,
            prevTargetPositionMs = seekHudTargetMs,
        )
        lastSeekTimeMs = now
        lastSeekDirection = result.direction
        consecutiveSeekCount = result.consecutiveCount
        seekHudDeltaMs = result.accumulatedDeltaMs
        seekHudTargetMs = result.targetPositionMs
        seekHudVisible = true

        controller.seekTo(result.targetPositionMs)
        revealControls()

        seekHudJob?.cancel()
        seekHudJob = scope.launch {
            delay(SeekStepCalculator.SEEK_HUD_TIMEOUT_MS)
            seekHudVisible = false
            consecutiveSeekCount = 0
            seekHudDeltaMs = 0L
            seekHudTargetMs = 0L
        }
    }

    fun togglePlayback() {
        if (controller.isPlaying) controller.pause() else controller.play()
    }

    // BACK/ESC 的决策统一走 TvNavigationPolicy(有单测):先收起控制层,再退出播放。
    fun applyPlayerBack() {
        val decision = TvNavigationPolicy.evaluatePlayerBack(
            controlsVisible = showControls || seekHudVisible,
            isErrorShowing = overlayError != null || playerError != null,
        )
        if (decision == TvNavigationPolicy.PlayerBackDecision.HIDE_CONTROLS_OVERLAY) {
            showControls = false
            seekHudVisible = false
            seekHudJob?.cancel()
            consecutiveSeekCount = 0
            seekHudDeltaMs = 0L
            seekHudTargetMs = 0L
        } else {
            onBack()
        }
    }

    fun switchEpisode(next: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        // 长按方向键会连发 KeyDown；700ms 内只切一次，避免连跳多集。
        if (now - lastEpisodeSwitchMs < EpisodeSwitchThrottleMs) return
        lastEpisodeSwitchMs = now
        if (next) onNext() else onPrevious()
    }

    // 读屏状态文案:播放页没有可见的状态文字,靠语义节点告诉辅助功能当前状态。
    val playbackStateLabel = when {
        isBuffering -> "缓冲中"
        isPlaying -> "播放中"
        else -> "已暂停"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(playerFocus)
            .focusable()
            // TalkBack/读屏:根节点声明页面与状态,并提供播放/快进/快退的自定义操作
            // (旧实现根节点无语义、glyph contentDescription=null,读屏只能读出"焦点")。
            .semantics {
                contentDescription = "播放页：$videoTitle"
                stateDescription = playbackStateLabel
                customActions = listOf(
                    CustomAccessibilityAction("播放/暂停") {
                        togglePlayback()
                        true
                    },
                    CustomAccessibilityAction("快进") {
                        performSeek(forward = true)
                        true
                    },
                    CustomAccessibilityAction("快退") {
                        performSeek(forward = false)
                        true
                    },
                )
            }
            .onPreviewKeyEvent { event ->
                // 错误层显示时把按键让给覆盖层内的"重试"按钮:根节点在隧穿阶段
                // 无条件消费 OK/方向键会让焦点按钮收不到 OK,用户只能退出重进。
                if (overlayError != null || playerError != null) return@onPreviewKeyEvent false
                val down = event.type == KeyEventType.KeyDown
                val up = event.type == KeyEventType.KeyUp
                when (event.key) {
                    Key.DirectionLeft, Key.MediaRewind -> {
                        if (down) {
                            performSeek(forward = false)
                        }
                        true
                    }
                    Key.DirectionRight, Key.MediaFastForward -> {
                        if (down) {
                            performSeek(forward = true)
                        }
                        true
                    }
                    Key.DirectionUp, Key.MediaPrevious -> {
                        if (down) {
                            switchEpisode(next = false)
                            revealControls()
                        }
                        true
                    }
                    Key.DirectionDown, Key.MediaNext -> {
                        if (down) {
                            switchEpisode(next = true)
                            revealControls()
                        }
                        true
                    }
                    Key.DirectionCenter, Key.Enter -> {
                        if (down) {
                            revealControls()
                            if (!okHeld) {
                                okHeld = true
                                okLongConsumed = false
                                okLongJob?.cancel()
                                if (hasOptions) {
                                    okLongJob = scope.launch {
                                        delay(550)
                                        if (okHeld) {
                                            okLongConsumed = true
                                            showOptions = true
                                        }
                                    }
                                }
                            }
                        }
                        if (up) {
                            okHeld = false
                            okLongJob?.cancel()
                            okLongJob = null
                            if (!okLongConsumed) togglePlayback()
                            okLongConsumed = false
                            revealControls()
                        }
                        true
                    }
                    Key.MediaPlayPause, Key.Spacebar -> {
                        if (down) {
                            togglePlayback()
                            revealControls()
                        }
                        true
                    }
                    Key.MediaPlay -> {
                        if (down) {
                            if (!controller.isPlaying) controller.play()
                            revealControls()
                        }
                        true
                    }
                    Key.MediaPause -> {
                        if (down) {
                            if (controller.isPlaying) controller.pause()
                            revealControls()
                        }
                        true
                    }
                    Key.Menu, Key.Info -> {
                        if (down && hasOptions) {
                            showOptions = true
                            revealControls()
                        }
                        true
                    }
                    Key.Escape -> {
                        if (down) applyPlayerBack()
                        true
                    }
                    // 遥控器 BACK 与系统 Activity 一致在抬起时触发:长按 BACK 的重复
                    // KeyDown 不会把"收起控制层"连续推进成"退出播放";上面的 BackHandler
                    // 仍作兜底(焦点不在本节点时按键到不了这里)。
                    Key.Back -> {
                        if (up) applyPlayerBack()
                        true
                    }
                    else -> false
                }
            },
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    layoutParams = android.view.ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                }
            },
            update = { view -> view.player = controller },
            // 视图移除时解绑 player 引用(controller 已在别处 release,防悬挂引用)
            onRelease = { view -> view.player = null },
            modifier = Modifier.fillMaxSize(),
        )
        // 首帧前的封面层:播放器黑屏期间先显示详情封面,首帧渲染后淡出。
        // 不参与焦点/按键(上面叠了手势层,这里只做展示)。
        AnimatedVisibility(visible = showPoster && posterUrl != null, exit = fadeOut()) {
            // 显式限制解码尺寸(1280×720):封面原图可达 4K,全尺寸解码在低端盒子上
            // 既慢又占内存;1080p 屏幕上 720p 封面经 Crop 后差异不可见。
            val posterModel = remember(posterUrl, context) {
                ImageRequest.Builder(context).data(posterUrl).size(1280, 720).build()
            }
            AsyncImage(
                model = posterModel,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                placeholder = ColorPainter(BackgroundDark),
                error = ColorPainter(BackgroundDark),
            )
        }
        // 触摸：左侧 30% 快退、右侧 30% 快进、中间播放/暂停。
        // 放在控制层下方，点顶部返回/选集胶囊时不会误触。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        revealControls()
                        val width = size.width.coerceAtLeast(1)
                        when {
                            offset.x < width * 0.3f -> performSeek(forward = false)
                            offset.x > width * 0.7f -> performSeek(forward = true)
                            else -> togglePlayback()
                        }
                    }
                },
        )
        // 缓冲指示：画面未停但流没跟上时给出“正在加载”反馈;读屏按 polite 播报。
        if (isBuffering) {
            LoadingIndicator(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics {
                        contentDescription = "正在缓冲"
                        liveRegion = LiveRegionMode.Polite
                    },
            )
        }
        // 播放失败自动恢复期间的文案:旧实现只有一圈无文案 spinner,用户无法
        // 判断是在重试、已卡死还是按键失灵。
        if (recoveryNotice != null && !isLoading && playerError == null && overlayError == null) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.38f))) {
                LoadingIndicator(message = recoveryNotice!!)
            }
        }
        // 切清晰度/换分P 的等待反馈:解析可能需要数秒(YouTube 冷解析更久),
        // 旧流仍在播放,不给提示用户会以为按键失灵。错误层优先于它。
        if (isLoading && overlayError == null && playerError == null) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.38f))) {
                LoadingIndicator(message = "正在切换播放源…")
            }
        }
        // 中央播放状态：暂停时常驻 ▶，恢复播放时短暂显示 ❚❚ 后淡出。
        // 缓冲(isBuffering)时隐藏——旧实现缓冲期间会画出「暂停 ▶」并盖住转圈，
        // 像视频已暂停/需要按 OK。
        PlaybackStateGlyph(
            isPlaying = isPlaying,
            isBuffering = isBuffering,
            modifier = Modifier.align(Alignment.Center),
        )
        // 快进快退 HUD 悬浮指示：大字显示跳转幅度与预计时间，按键松开后淡出。
        AnimatedVisibility(
            visible = seekHudVisible && playerError == null && overlayError == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center),
        ) {
            SeekHud(
                deltaMs = seekHudDeltaMs,
                targetPositionMs = seekHudTargetMs,
                durationMs = durationMs,
            )
        }
        // 控制条与解析失败错误层互斥渲染：错误层盖在控制条上时，
        // 焦点可能落在被遮挡的控件上（看不见却拿到焦点）。
        if (overlayError != null) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.78f))) {
                ErrorView(
                    message = overlayError,
                    onRetry = onRetryResolve,
                    autoFocusRetry = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else if (showControls) {
            // ↑ 上一集在两个维度可用:多P 当前不在第 1 页,或合集队列存在前一集。
            val canGoPrevious = playbackResult.pages.currentPage > 0 ||
                (collection?.currentIndex ?: -1) > 0
            ControlsOverlay(
                videoTitle = videoTitle,
                playbackResult = playbackResult,
                collection = collection,
                positionMs = positionMs,
                durationMs = durationMs,
                hasPrevious = canGoPrevious,
                hasNext = hasAutoNext,
                onOptionsClick = { showOptions = true },
                onBack = onBack,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (showOptions) {
            PlaybackOptionsDialog(
                playbackResult = playbackResult,
                onSelectQuality = onSelectQuality,
                onSelectPage = onSelectPage,
                onDismiss = { showOptions = false },
            )
        }
    }
}

@Composable
private fun PlaybackStateGlyph(
    isPlaying: Boolean,
    isBuffering: Boolean,
    modifier: Modifier = Modifier,
) {
    // 缓冲/首次加载时 media3 的 isPlaying 为 false(STATE_BUFFERING),旧实现会
    // 在缓冲期间常驻「暂停 ▶」圆盘并盖住缓冲转圈,像视频已暂停/需要按 OK。
    // 初值 false:进入播放页的首帧不发"已暂停"信号(状态回调到达后由 effect 决定)。
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(isPlaying, isBuffering) {
        visible = !isPlaying && !isBuffering
        if (isPlaying) {
            // 恢复播放短暂显示 ❚❚ 后淡出。
            visible = true
            delay(800)
            visible = false
        }
    }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        // 读屏没有画面:中央暂停/播放图标必须有文字语义(旧实现 contentDescription=null)。
        modifier = modifier.semantics {
            // 缓冲时读屏不能念"已暂停":转圈期间 media3 的 isPlaying 为 false。
            contentDescription = when {
                isBuffering -> "缓冲中"
                isPlaying -> "播放中"
                else -> "已暂停"
            }
        },
    ) {
        Box(
            modifier = Modifier
                .size(96.dp)
                .background(Color.Black.copy(alpha = 0.55f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (isPlaying) {
                Row(
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.height(44.dp),
                ) {
                    repeat(2) {
                        Box(
                            modifier = Modifier
                                .width(13.dp)
                                .fillMaxHeight()
                                .background(Color.White, RoundedCornerShape(2.dp)),
                        )
                    }
                }
            } else {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(56.dp),
                )
            }
        }
    }
}

@Composable
private fun SeekDirectionGlyph(
    isForward: Boolean,
    modifier: Modifier = Modifier,
    color: Color = Color.White,
) {
    androidx.compose.foundation.Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path1 = androidx.compose.ui.graphics.Path().apply {
            if (isForward) {
                moveTo(0f, 0f)
                lineTo(w * 0.46f, h * 0.5f)
                lineTo(0f, h)
                close()
            } else {
                moveTo(w * 0.46f, 0f)
                lineTo(0f, h * 0.5f)
                lineTo(w * 0.46f, h)
                close()
            }
        }
        val path2 = androidx.compose.ui.graphics.Path().apply {
            if (isForward) {
                moveTo(w * 0.48f, 0f)
                lineTo(w * 0.94f, h * 0.5f)
                lineTo(w * 0.48f, h)
                close()
            } else {
                moveTo(w * 0.94f, 0f)
                lineTo(w * 0.48f, h * 0.5f)
                lineTo(w * 0.94f, h)
                close()
            }
        }
        drawPath(path1, color)
        drawPath(path2, color)
    }
}

@Composable
private fun SeekHud(
    deltaMs: Long,
    targetPositionMs: Long,
    durationMs: Long,
    modifier: Modifier = Modifier,
) {
    val isForward = deltaMs >= 0
    val deltaText = SeekStepCalculator.formatDelta(deltaMs)
    val targetText = SeekStepCalculator.formatTarget(targetPositionMs, durationMs)

    Box(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(12.dp))
            .padding(horizontal = 28.dp, vertical = 14.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "${if (isForward) "快进" else "快退"} $deltaText，跳转到 $targetText"
                liveRegion = LiveRegionMode.Polite
            },
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
            ) {
                SeekDirectionGlyph(
                    isForward = isForward,
                    modifier = Modifier.size(width = 24.dp, height = 18.dp),
                )
                Text(
                    text = deltaText,
                    color = Color.White,
                    fontSize = 26.sp,
                    lineHeight = 32.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = targetText,
                color = com.example.mediacenter.ui.theme.TextSecondary,
                fontSize = 16.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

private const val EpisodeSwitchThrottleMs = 700L

// 播放失败自动恢复预算:尝试次数与总时长任一超限即展示错误层(见 onPlayerError)。
private const val MAX_AUTO_RECOVERY_ATTEMPTS = 6
private const val AUTO_RECOVERY_BUDGET_MS = 90_000L

/** 暂停后仍刷新进度条的窗口(最后交互起算):覆盖遥控器 seek 的即时反馈,之后停止轮询。 */
private const val PAUSED_REFRESH_WINDOW_MS = 3_000L

/** 带宽采样间隔:8s 一次,既够快跟上链路变化,也不会太密而误判(切档本身有 20s 冷却)。 */
private const val BANDWIDTH_SAMPLE_INTERVAL_MS = 8_000L
