package com.example.mediacenter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.exoplayer2.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import com.example.mediacenter.data.AppUpdateInfo
import com.example.mediacenter.data.MediaApi
import com.example.mediacenter.data.MediaRepository
import com.example.mediacenter.player.CappedLoadErrorHandlingPolicy
import com.example.mediacenter.player.PlayerViewHolder
import com.example.mediacenter.log.AppLog
import com.example.mediacenter.ui.MediaUiState
import com.example.mediacenter.ui.MediaViewModel
import com.example.mediacenter.ui.MediaViewModelFactory
import com.example.mediacenter.ui.TvNavigationPolicy
import com.example.mediacenter.ui.config.MaxPlaybackRetries
import com.example.mediacenter.ui.theme.DetailFocusTarget
import com.example.mediacenter.ui.theme.HomeFocusArea
import com.example.mediacenter.ui.theme.HomeFocusTarget
import com.example.mediacenter.update.AppUpdateManager
import com.example.mediacenter.update.UpdateCheckGuard
import com.example.mediacenter.update.UpdateCheckResult
import com.example.mediacenter.update.UpdateDownloadResult
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import kotlinx.coroutines.launch
import com.example.mediacenter.ui.home.clearHomeVideoList
import com.example.mediacenter.ui.home.VideoGridAdapter
import com.example.mediacenter.ui.home.videoGrid
import com.example.mediacenter.ui.home.prefetchVisibleHomeDetails
import com.example.mediacenter.ui.home.renderHome
import com.example.mediacenter.ui.closeSearchPanel
import com.example.mediacenter.ui.homeDefaultCategoryTarget
import com.example.mediacenter.ui.updatePlayerErrorOverlay
import com.example.mediacenter.ui.PlayerErrorOverlayKey
import com.example.mediacenter.ui.updatePlayerRetryOverlay
import com.example.mediacenter.ui.details.renderDetails
import com.example.mediacenter.ui.player.renderPlayer
import com.example.mediacenter.ui.showUpdateFailureDialog
import com.example.mediacenter.ui.showUpdateMessage
import com.example.mediacenter.ui.promptInstallUpdate
import com.example.mediacenter.ui.showUpdateAvailableDialog
import com.example.mediacenter.ui.showUpdateDownloadDialog
import com.example.mediacenter.ui.UpdateDownloadDialog
import com.example.mediacenter.ui.handleInstallLaunch
import com.example.mediacenter.ui.player.releasePlayer
import com.example.mediacenter.ui.home.resetHomeDetailsPrefetch
import com.example.mediacenter.ui.components.gridColumns
import com.example.mediacenter.ui.closeSettings
import com.example.mediacenter.ui.settings.renderSettings

class MainActivity : ComponentActivity() {
    // MediaApi 实例按需构建并全 Activity 复用:MediaApi 本身构造廉价(OkHttp 客户端在
    // 首个请求所在的 IO 线程才构建并等待 TLS 初始化),这里再包一层 lazy,
    // 保证 ViewModel/AppUpdateManager 共用同一实例,且主线程不触发 awaitInit。
    internal val mediaApi: MediaApi by lazy { MediaApi(BuildConfig.MEDIA_SERVER_URL) }

    internal val viewModel: MediaViewModel by viewModels {
        MediaViewModelFactory(
            MediaRepository(
                api = mediaApi,
                prefs = getSharedPreferences("media_prefs", Context.MODE_PRIVATE),
                context = applicationContext,
            ),
            // 播放带宽估计要跨会话记忆(起播时选初始档位),这里把应用上下文交给 ViewModel。
            applicationContext,
        )
    }

    internal lateinit var root: FrameLayout
    internal var currentState: MediaUiState = MediaUiState()
    internal var renderedState: MediaUiState? = null
    internal var renderedSearchVisible: Boolean = false
    internal var searchVisible: Boolean = false
    // 独立设置页可见性(与 searchVisible 同一套整屏路由机制):顶栏「设置」进入,BACK 回首页。
    internal var renderedSettingsVisible: Boolean = false
    internal var settingsVisible: Boolean = false
    internal var player: ExoPlayer? = null
    internal var currentPlayerUrl: String? = null
    // 网络恢复自动重试:legacy 目标是不稳定的旧 TV 盒子,断网→恢复后若停在错误页,
    // 用户必须手动重试。API 24+ 回调收进独立类(net/LegacyNetworkRestoreCallback.kt),
    // 这里只持本工程接口引用,低版本设备不触达高版本类加载。
    internal var networkRestoreHandle: com.example.mediacenter.net.NetworkRestoreHandle? = null
    // API 19~23 没有 registerDefaultNetworkCallback:用 CONNECTIVITY_ACTION 动态广播兜底,
    // onDestroy 时注销(与 networkRestoreHandle 同一套生命周期)。
    internal var connectivityReceiver: BroadcastReceiver? = null
    // 播放页画面旋转。TV 本身不能像手机一样物理转屏,所以对“竖向编码但需要横看”的视频
    // 旋转播放器画面本身。自动恢复重建同一视频时保持手动选择;换视频后重新自动检测。
    internal var playerRotationVideoId: String? = null
    internal var playerVideoRotationDegrees: Int = 0
    internal var playerVideoRotationUserSet: Boolean = false
    internal var playerSurface: PlayerViewHolder? = null
    internal var playerScreen: FrameLayout? = null
    // 播放页控制层收起回调:按 BACK 先隐藏信息层再退出(TV 规范)。
    // 返回 true 表示成功隐藏并消费按键;false 表示控制层未显示/无此动作。
    internal var hidePlayerControlsAction: (() -> Boolean)? = null
    internal var homeFocusArea: HomeFocusArea = HomeFocusArea.Category
    internal var rememberedCategoryId: String? = null
    internal val rememberedVideoFocusByCategory = mutableMapOf<String, String>()
    internal var pendingHomeFocus: HomeFocusTarget? = null
    private var lastBackPressTime = 0L
    // 首次进入首页只把焦点放到当前分类标签一次；之后从详情/播放/搜索返回
    // 仍按用户最后所在区域恢复，不被强制拉回分类栏。
    internal var homeInitialFocusApplied = false
    internal var pendingCategorySelect: Runnable? = null
    internal var prefetchedVisibleVideoIds: List<String> = emptyList()
    internal var homeVideoRecycler: RecyclerView? = null
    internal var homeVideoAdapter: VideoGridAdapter? = null
    internal var savedGridState: Parcelable? = null
    internal var selectedPlaybackOptionId: String? = null
    // 详情页清晰度 chips 选中的 qn(availableQualities 驱动;null = 未选,用默认清晰度)
    internal var selectedQualityQn: Int? = null
    internal var selectedPlaybackVideoId: String? = null
    internal var detailFocusTarget: DetailFocusTarget = DetailFocusTarget.Play
    internal val playbackLoadErrorHandlingPolicy = CappedLoadErrorHandlingPolicy(MaxPlaybackRetries)
    // 瞬时 5xx 自动恢复期间盖在播放画面上的“正在重试…”提示,避免重试窗口里只剩黑屏/卡帧。
    internal var playerRetryOverlay: View? = null
    // 当前重试遮罩的文案:切清晰度/重试共用同一遮罩,文案变化时重建提示。
    internal var playerRetryOverlayMessage: String? = null
    internal var playerErrorOverlay: View? = null
    // 当前错误遮罩对应的文案/标题/透明度(见 updatePlayerErrorOverlay):变化时重建。
    internal var playerErrorOverlayKey: PlayerErrorOverlayKey? = null
    // 页面弹窗统一登记集合(设置页 Dialogs.kt 全部弹窗):onDestroy 统一 dismiss,避免 WindowLeaked。
    // 弱引用集合:用户已正常关闭的弹窗不被 Activity 长期持有。
    internal val settingsDialogs: MutableSet<android.app.Dialog> =
        Collections.newSetFromMap(WeakHashMap<android.app.Dialog, Boolean>())
    // 切清晰度重建播放器前捕获的精确播放位置(-1 表示无):新流 prepare 时直接 seek,
    // 旧实现按旧 option id 保存进度、新 key 读取=0,切档后从 0:00 重播。
    internal var pendingPlaybackSeekPosition: Long = -1L
    internal lateinit var appUpdateManager: AppUpdateManager
    internal var pendingUpdateApk: File? = null
    // 安装权限页是否已自动拉起过(一次性):避免从系统设置返回时循环跳转。
    internal var installPermissionRequested: Boolean = false
    // 更新已下载完但用户正在播放/看详情:先记下,回到首页再弹安装提示。
    // 旧实现不分页面直接弹框,会盖在播放画面上并抢走遥控器焦点。
    internal var pendingUpdatePrompt: UpdateDownloadResult.Ready? = null
    // 更新检查/下载是否已启动(首页就绪后只启动一次)。
    private var updateCheckStarted = false
    // 启动兜底的延迟检查(12s):Activity 销毁时移除,避免销毁后仍触发检查/弹窗。
    private var updateCheckRunnable: Runnable? = null
    // 检查/下载是否正在进行:自动检查与手动检查(系统诊断弹窗)可能交叉触发,
    // 并发会重复下载同一 APK 并叠出多个结果弹窗,必须互斥。
    private var updateCheckInProgress = false
    // 下载是否正在进行:检查与下载拆分后单独守卫,避免「更新」被连点重复下载。
    private var updateDownloadInProgress = false
    // 下载进度弹窗:后台下载/完成/失败/Activity 销毁时关闭,避免窗口泄漏。
    internal var updateDownloadDialog: UpdateDownloadDialog? = null
    // 页面忙碌时被推迟的更新失败提示(回到首页再弹,避免抢播放/详情焦点)。
    // 带上与该失败阶段匹配的重试动作:检查失败重查、下载失败重下同一版本。
    private var pendingUpdateFailure: PendingUpdateFailure? = null
    // 被推迟的无损提示(如手动检查的「已是最新版本」)。
    private var pendingUpdateMessage: String? = null
    // “播放已稳定”计时器:STATE_READY 后延迟触发;只有同一地址连续顺畅播放超过窗口
    // 才把 ViewModel 的恢复额度清零,防止“就绪即失败”的流陷入无限恢复循环。
    internal var playbackStabilityRunnable: Runnable? = null
    // 播放中周期性带宽采样(自适应升/降档),见 PlayerManager.scheduleBandwidthSampling。
    internal var bandwidthSamplingRunnable: Runnable? = null
    // ExoPlayer 2.x 的 ExoPlayer 接口不暴露带宽计,必须自己建一个交给 Builder,
    // 采样时读它的 bitrateEstimate(全 Activity 复用,退出播放不销毁)。
    internal val playbackBandwidthMeter: com.google.android.exoplayer2.upstream.DefaultBandwidthMeter by lazy {
        com.google.android.exoplayer2.upstream.DefaultBandwidthMeter.Builder(applicationContext).build()
    }
    internal val pendingTextUpdates = WeakHashMap<TextView, String>()
    // 系统诊断弹窗触发:焦点已在最左分类时连续按左键的次数,达 5 次触发弹窗。
    internal var leftEdgePressCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.i("Activity", "onCreate restored=${savedInstanceState != null} server=${BuildConfig.MEDIA_SERVER_URL}")

        root = FrameLayout(this)
        setContentView(root)
        appUpdateManager = AppUpdateManager(
            this,
            mediaApi,
            onPendingConfirm = { confirm ->
                // 确认框/兼容安装 Intent 必须由前台 Activity 启动(BAL 限制);
                // 本 Activity 正在前台。启动失败也要给用户可操作反馈,不能静默。
                runCatching { startActivity(confirm) }
                    .onFailure {
                        AppLog.w("Update", "launch install confirm failed: " + it.message, it)
                        root.post {
                            if (!isFinishing) showUpdateMessage("无法打开系统安装界面，请重试或手动安装更新包")
                        }
                    }
            },
            onInstallFailed = { message ->
                // 安装阶段失败(下载已成功):弹「更新失败」+ 重试,不再静默停在旧版本。
                root.post { if (!isFinishing) showUpdateFailureDialog(message) }
            },
        )

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        currentState.playing != null -> {
                            // 切档失败遮罩盖在仍在播放的画面上:BACK 先收起遮罩(保留播放),
                            // 再按才走「隐藏控制层 → 退出」的既有契约。
                            if (currentState.error != null && playerErrorOverlay != null) {
                                viewModel.dismissPlaybackError()
                                return
                            }
                            val errorShowing = playerErrorOverlay?.visibility == View.VISIBLE ||
                                playerRetryOverlay?.visibility == View.VISIBLE
                            val decision = TvNavigationPolicy.evaluatePlayerBack(
                                controlsVisible = hidePlayerControlsAction != null,
                                isErrorShowing = errorShowing,
                            )
                            if (decision == TvNavigationPolicy.PlayerBackDecision.HIDE_CONTROLS_OVERLAY &&
                                hidePlayerControlsAction?.invoke() == true
                            ) {
                                // 控制条已收起，消费本次返回键，不中断播放
                            } else {
                                hidePlayerControlsAction = null
                                viewModel.back()
                            }
                        }
                        currentState.selected != null -> {
                            homeFocusArea = HomeFocusArea.Video
                            // 不再钉死到第一个视频：置空 pendingHomeFocus，让
                            // homeFocusTargetFor 走 rememberedVideoFocusByCategory
                            // 恢复用户离开前的卡片(滚动位置由 savedGridState 恢复)。
                            pendingHomeFocus = null
                            viewModel.back()
                        }
                        // 设置页:BACK 回首页并把焦点交回顶栏「设置」按钮(不重建丢焦)。
                        settingsVisible -> closeSettings()
                        // 搜索面板(含已出结果的搜索)统一走 closeSearchPanel:
                        // 有关键词时由 ViewModel 恢复分类内容并把焦点交回分类 chip。
                        searchVisible -> closeSearchPanel()
                        else -> {
                            // 「再按一次退出」的双击时序只比较时间差,用 elapsedRealtime 不受系统改时间影响。
                            val now = SystemClock.elapsedRealtime()
                            // 焦点还在内容卡/空态按钮/顶栏时先回当前分类标签;
                            // 已在分类栏才进入"再按一次退出"的双击时序。
                            val hasContentOrTopBarFocus = homeFocusArea == HomeFocusArea.Video ||
                                homeFocusArea == HomeFocusArea.Search
                            val (result, updatedBackPressTime) = TvNavigationPolicy.evaluateHomeBack(
                                hasContentOrTopBarFocus = hasContentOrTopBarFocus,
                                nowMs = now,
                                lastBackPressMs = lastBackPressTime,
                            )
                            when (result) {
                                TvNavigationPolicy.HomeBackResult.REFOCUS_CATEGORY_TAB -> {
                                    pendingHomeFocus = homeDefaultCategoryTarget(currentState)
                                    homeFocusArea = HomeFocusArea.Category
                                    invalidateUi()
                                }
                                TvNavigationPolicy.HomeBackResult.SHOW_EXIT_TOAST -> {
                                    lastBackPressTime = updatedBackPressTime
                                    Toast.makeText(this@MainActivity, "再按一次退出应用", Toast.LENGTH_SHORT).show()
                                }
                                TvNavigationPolicy.HomeBackResult.FINISH_ACTIVITY -> {
                                    isEnabled = false
                                    onBackPressedDispatcher.onBackPressed()
                                    isEnabled = true
                                }
                            }
                        }
                    }
                }
            },
        )

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state ->
                    currentState = state
                    try {
                        render(state)
                    } catch (e: Exception) {
                        AppLog.e("Render", "render failed, resetting for recovery", e)
                        renderedState = null
                    }
                }
            }
        }
        // 更新检查延后到首页内容就绪(见 maybeStartUpdateCheck):启动瞬间下载
        // ~5.8MB APK 会与首屏/缩略图争带宽。这里 12s 兜底,保证首页加载失败/
        // 分类为空时也会检查一次。
        updateCheckRunnable = Runnable { maybeStartUpdateCheck(force = true) }.also { runnable ->
            root.postDelayed(runnable, 12_000)
        }
        registerNetworkRestore()
    }

    /**
     * 注册网络恢复监听:网络从断开→恢复(onAvailable)且 ViewModel 当前处于错误态时,
     * 自动触发 retry。legacy 目标是网络不稳定的旧 TV 盒子,这是最高价值体验缺口
     * (断网恢复后无需用户手动重试)。
     *
     * API 24+ 使用 registerDefaultNetworkCallback;API 19~23 降级为 CONNECTIVITY_ACTION
     * 动态广播(带 ACTION_NETWORK_INFORMATION_STATE 变化),同样只在错误态时触发重试。
     */
    private fun registerNetworkRestore() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            registerLegacyConnectivityReceiver(cm)
            return
        }
        try {
            // 高版本回调类只在这个 ≥N 分支触达(见 net/LegacyNetworkRestoreCallback.kt)。
            networkRestoreHandle = com.example.mediacenter.net.LegacyNetworkRestoreHandle.register(cm) {
                runOnUiThread {
                    val s = currentState
                    if (s.error != null && s.items.isEmpty() && !s.loading) {
                        AppLog.i("Net", "network restored, auto-retry on error state")
                        viewModel.retry()
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.w("Net", "registerDefaultNetworkCallback failed: ${e.message}", e)
        }
    }

    /** API 19~23:CONNECTIVITY_ACTION 广播仅在"有可用网络且当前是首页错误态"时重试。 */
    @Suppress("DEPRECATION")
    private fun registerLegacyConnectivityReceiver(cm: ConnectivityManager) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ConnectivityManager.CONNECTIVITY_ACTION) return
                val info = runCatching {
                    @Suppress("DEPRECATION")
                    cm.activeNetworkInfo
                }.getOrNull()
                if (info == null || !info.isConnected) return
                runOnUiThread {
                    val s = currentState
                    if (s.error != null && s.items.isEmpty() && !s.loading) {
                        AppLog.i("Net", "network restored (broadcast), auto-retry on error state")
                        viewModel.retry()
                    }
                }
            }
        }
        val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)
        try {
            registerReceiver(receiver, filter)
            connectivityReceiver = receiver
        } catch (e: Exception) {
            AppLog.w("Net", "register CONNECTIVITY_ACTION receiver failed: ${e.message}", e)
        }
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置/通知侧栏返回时窗口焦点被系统拿走，播放页的 screen
        // 不会重建；这里重新拿回焦点，否则遥控器整个播放页无响应。
        if (currentState.playing != null) playerScreen?.requestFocus()
        // 从「安装未知应用」权限页授权返回:有待安装包且权限已真正开启时,自动续走安装,
        // 用户不必再点一次「立即安装」。严格条件化,不会循环跳系统设置:
        //   - installPermissionRequested:本包确实经历过一次权限引导(用户主动点过安装);
        //   - canInstallPackages():AppUpdateManager 封装 API≥26 直接 true / 否则 canRequestPackageInstalls,
        //     未授权时为 false → 直接 return,不再 launch,也就不会再弹权限页。
        val apk = pendingUpdateApk
        if (apk != null && installPermissionRequested && appUpdateManager.canInstallPackages()) {
            AppLog.i("Update", "install permission granted, resume install on onResume")
            lifecycleScope.launch {
                handleInstallLaunch(appUpdateManager.launchInstaller(apk), apk)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        AppLog.i("Activity", "onStop, releasing player")
        player?.pause()
        releasePlayer()
        renderedState = null
    }

    override fun onDestroy() {
        AppLog.i("Activity", "onDestroy")
        // 网络恢复回调只在 API 24+ 注册过(句柄非 null 即证明已注册,无需再判版本);
        // unregisterNetworkCallback(API 21+)只在高版本类内部被调用,低版本走不到这里。
        networkRestoreHandle?.let { handle ->
            runCatching { handle.unregister() }
            networkRestoreHandle = null
        }
        // API 19~23 的 CONNECTIVITY_ACTION 广播接收器:随 Activity 销毁注销,避免泄漏。
        connectivityReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            connectivityReceiver = null
        }
        // 下载进度弹窗挂在 Activity 窗口上:随 Activity 销毁关闭,避免 WindowLeaked。
        updateDownloadDialog?.dismiss()
        updateDownloadDialog = null
        // 设置页弹窗同理(二次确认/日志阅读),统一关闭后清空引用。
        settingsDialogs.forEach { runCatching { it.dismiss() } }
        settingsDialogs.clear()
        updateCheckRunnable?.let { root.removeCallbacks(it) }
        updateCheckRunnable = null
        // 注销安装结果广播 + 移除超时兜底,避免 receiver 泄漏到进程结束(幂等)。
        appUpdateManager.release()
        releasePlayer()
        super.onDestroy()
    }

    internal fun invalidateUi() {
        renderedState = null
        // 保存 RecyclerView 滚动位置,重建后恢复(见 videoGrid)
        if (savedGridState == null) {
            savedGridState = homeVideoRecycler?.layoutManager?.onSaveInstanceState()
        }
        render(currentState)
    }

    private fun render(state: MediaUiState) {
        if (renderedState == state && renderedSearchVisible == searchVisible &&
            renderedSettingsVisible == settingsVisible
        ) {
            return
        }
        // 设置页已在屏上:任何 StateFlow 变化(清历史回填、首页 loading、搜索/观看历史刷新等)
        // 都不再整页重建。旧实现每次都 renderSettings(),导致焦点跳回「返回」、say() 反馈丢失、
        // 重复请求 /health 与主线程扫缓存。设置页不依赖网格字段,各 action 的回填自行更新 View;
        // 关闭设置页时 closeSettings 置 settingsVisible=false 并 invalidateUi,下次自然走首页重建。
        if (settingsVisible && renderedSettingsVisible && state.playing == null && state.selected == null) {
            renderedState = state
            return
        }
        val previousState = renderedState
        if (previousState != null && updateHomeInPlaceIfPossible(previousState, state)) {
            renderedState = state
            renderedSearchVisible = searchVisible
            return
        }
        renderedState = state
        renderedSearchVisible = searchVisible
        renderedSettingsVisible = settingsVisible

        if (state.playing == null) {
            // 离开播放页:清掉换源保进度缓存,避免下次进播放页误用旧位置。
            pendingPlaybackSeekPosition = -1L
        }
        when {
            state.playing != null -> {
                clearHomeVideoList()
                resetHomeDetailsPrefetch()
                renderPlayer(state)
                // 播放等待提示:自动恢复显示"正在重试…",切清晰度显示"正在切换清晰度…";
                // 切集/切分页同样 loading,但不套用这两种文案(避免误导)。
                val loadingHint = when {
                    state.loading && state.error == null && state.recoveringPlayback -> "正在重试…"
                    state.loading && state.error == null && state.switchingQuality -> "正在切换清晰度…"
                    else -> null
                }
                updatePlayerRetryOverlay(loadingHint != null, loadingHint ?: "正在重试…")
                // 错误遮罩按场景区分:切档失败显示「切换清晰度失败」且「重试」重切目标 qn
                // (旧流仍在播,遮罩半透明不盖画面);普通播放失败「重试」清错误重建播放器。
                val qualitySwitchFailed = state.errorIsQualitySwitch
                updatePlayerErrorOverlay(
                    error = state.error,
                    title = if (qualitySwitchFailed) "切换清晰度失败" else "播放失败",
                    translucent = qualitySwitchFailed,
                    onRetry = {
                        if (qualitySwitchFailed) {
                            viewModel.selectPlaybackQuality(state.failedQualityQn)
                        } else {
                            viewModel.dismissPlaybackError()
                        }
                    },
                )
            }
            state.selected != null -> {
                // 进详情前保存网格滚动位置，返回时 videoGrid 用它恢复
                // (此前只有 invalidateUi 会存，直接进详情会丢滚动位置)。
                if (savedGridState == null) {
                    savedGridState = homeVideoRecycler?.layoutManager?.onSaveInstanceState()
                }
                clearHomeVideoList()
                resetHomeDetailsPrefetch()
                releasePlayer()
                renderDetails(state)
            }
            else -> {
                releasePlayer()
                if (settingsVisible) {
                    renderSettings()
                } else {
                    renderHome(state)
                }
                // 首页内容已就绪:此时才开始检查/下载更新(见 maybeStartUpdateCheck)。
                maybeStartUpdateCheck()
                // 播放/详情期间被推迟的更新安装提示:回到首页后再弹,避免在播放画面上
                // 抢焦点(习惯性按 OK 可能误触"安装更新")。
                pendingUpdatePrompt?.let { pending ->
                    pendingUpdatePrompt = null
                    root.post { if (!isFinishing) promptInstallUpdate(pending) }
                }
                pendingUpdateFailure?.let { pending ->
                    pendingUpdateFailure = null
                    root.post { if (!isFinishing) showUpdateFailureDialog(pending.message, pending.retry) }
                }
                pendingUpdateMessage?.let { message ->
                    pendingUpdateMessage = null
                    root.post { if (!isFinishing) showUpdateMessage(message) }
                }
            }
        }
    }

    /**
     * 系统诊断弹窗的「检查更新」入口:弹窗关闭后由按钮调用(见 showSystemInfoDialog)。
     * 用户主动检查必须给出明确结果反馈,因此按手动语义执行:绕过自动检查的一次性
     * 守卫与"首页必须有内容"限制,发现新版本走下载/安装、已是最新提示、失败可重试。
     */
    internal fun checkUpdateManually() {
        maybeStartUpdateCheck(force = true, manual = true)
    }

    /**
     * 更新失败弹窗的「重试」入口:用户主动重试,同样按手动语义执行——重试成功且
     * 已是最新时也要给「已是最新版本」反馈,不能静默;安装失败后用户可能已按提示
     * 去开启"安装未知应用"权限,重试要能重新走完整流程。
     */
    internal fun retryUpdateCheck() {
        maybeStartUpdateCheck(force = true, manual = true)
    }

    /**
     * 检查更新:首页内容就绪后才开始,避免启动瞬间与首屏、缩略图抢带宽。
     * 播放/详情/搜索页可见时不启动(下载 + 可能的弹窗会打扰观看);离开播放页
     * 回首页的 render 会再次触发(见 render 的 else 分支)。force=true 是启动兜底。
     *
     * manual=true 表示用户在设置页或「系统诊断信息」弹窗里主动点「检查更新」、
     * 或失败弹窗点「重试」:不受一次性守卫、首页内容与设置页守卫限制,且无论
     * 结果都给明确反馈;播放/详情/搜索页仍挡,不会在播放时弹窗打断。
     * (自动检查「发现新版本」照常弹安装框,「已是最新」保持静默不打扰用户。)
     */
    private fun maybeStartUpdateCheck(force: Boolean = false, manual: Boolean = false) {
        // 并发守卫:自动检查与手动检查可能交叉触发,重复进入会叠出多个结果弹窗。
        if (updateDownloadInProgress) {
            if (manual) Toast.makeText(this, "正在下载更新…", Toast.LENGTH_SHORT).show()
            return
        }
        if (updateCheckInProgress) {
            if (manual) Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
            return
        }
        if (updateCheckStarted && !manual) return
        val state = currentState
        // 页面守卫:播放/详情/搜索仍挡手动检查;设置页仅挡自动检查——设置页的
        // 「检查更新」是手动操作,挡住会永久无反应(设置页上 settingsVisible 恒为真)。
        if (
            UpdateCheckGuard.isBlocked(
                playing = state.playing != null,
                selected = state.selected != null,
                searchVisible = searchVisible,
                settingsVisible = settingsVisible,
                manual = manual,
            )
        ) return
        // 手动检查是用户明确操作:首页为空/加载失败时也要给结果反馈。
        if (!force && !manual && state.items.isEmpty()) return
        updateCheckStarted = true
        updateCheckInProgress = true
        if (manual) Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = try {
                // 只检查:下载改为用户确认后进行,对齐 normal 的"先询问再下载"。
                appUpdateManager.check()
            } finally {
                updateCheckInProgress = false
            }
            when (result) {
                // 自动检查已是最新保持静默;手动检查必须明确告知。
                UpdateCheckResult.NoUpdate -> if (manual) showUpdateInfo("已是最新版本", manual)
                // 检查失败统一弹「更新失败 + 原因 + 重试」,不再只能「知道了」。
                is UpdateCheckResult.Failed -> showUpdateFailure(result.message, manual) { retryUpdateCheck() }
                // 发现新版本先询问(体积 + 说明),用户点「更新」才下载。
                is UpdateCheckResult.Available -> showUpdateAvailableDialog(result.info) {
                    beginUpdateDownload(result.info)
                }
            }
        }
    }

    /**
     * 用户确认「更新」后开始下载:进度弹窗 + 100ms 节流的主线程百分比刷新。
     * 选「后台下载」只关弹窗,协程继续;完成后仍走 presentUpdatePrompt 的延迟
     * 逻辑(播放/详情中先记住、回首页再提示安装),失败带阶段匹配的重试。
     */
    private fun beginUpdateDownload(info: AppUpdateInfo) {
        if (updateDownloadInProgress) return
        updateDownloadInProgress = true
        val progressDialog = showUpdateDownloadDialog(info) {
            // 后台下载:仅关闭弹窗,下载继续;完成/失败时会再提示。
            updateDownloadDialog = null
        }
        updateDownloadDialog = progressDialog
        lifecycleScope.launch {
            val result = try {
                appUpdateManager.download(info) { progress -> progressDialog.update(progress) }
            } finally {
                updateDownloadInProgress = false
                updateDownloadDialog = null
                progressDialog.dismiss()
            }
            when (result) {
                is UpdateDownloadResult.Ready -> presentUpdatePrompt(result)
                is UpdateDownloadResult.Failed -> showUpdateFailure(result.message) {
                    // 下载失败重试同一版本,不让用户从"检查"重新点一遍。
                    beginUpdateDownload(info)
                }
            }
        }
    }

    /**
     * 更新失败提示:弹窗带与失败阶段匹配的「重试」;播放/详情/搜索中先记下
     * (连同重试动作),回首页再弹,避免抢播放/详情焦点。手动检查(manual=true)
     * 在设置页直接弹,不等回首页(结果推迟到离开设置页才反馈等于无反应)。
     */
    private fun showUpdateFailure(message: String, manual: Boolean = false, retry: () -> Unit) {
        if (
            UpdateCheckGuard.isBlocked(
                playing = currentState.playing != null,
                selected = currentState.selected != null,
                searchVisible = searchVisible,
                settingsVisible = settingsVisible,
                manual = manual,
            )
        ) {
            pendingUpdateFailure = PendingUpdateFailure(message, retry)
        } else {
            showUpdateFailureDialog(message, retry)
        }
    }

    /**
     * 无损提示(如手动检查的「已是最新版本」):同样避免在播放/详情里抢焦点;
     * 手动检查在设置页直接弹(见 showUpdateFailure 的说明)。
     */
    private fun showUpdateInfo(message: String, manual: Boolean = false) {
        if (
            UpdateCheckGuard.isBlocked(
                playing = currentState.playing != null,
                selected = currentState.selected != null,
                searchVisible = searchVisible,
                settingsVisible = settingsVisible,
                manual = manual,
            )
        ) {
            pendingUpdateMessage = message
        } else {
            showUpdateMessage(message)
        }
    }

    /**
     * 弹出更新安装框前的页面判断:播放/详情/搜索层可见时先记下来,回首页再提示。
     * 更新包已下载完,推迟只影响"何时提示",不影响安装流程。
     */
    private fun presentUpdatePrompt(result: UpdateDownloadResult.Ready) {
        if (currentState.playing != null || currentState.selected != null || searchVisible || settingsVisible) {
            pendingUpdatePrompt = result
            AppLog.i("Update", "install prompt deferred: content screen visible")
            return
        }
        promptInstallUpdate(result)
    }

    private fun updateHomeInPlaceIfPossible(previous: MediaUiState, state: MediaUiState): Boolean {
        val adapter = homeVideoAdapter ?: return false
        // 搜索面板可见性变化必须整屏重建;面板内已出结果时允许原地刷新网格
        // (分页/静默刷新),避免每次 state 变化都重建面板把焦点从结果卡上甩掉。
        if (renderedSearchVisible != searchVisible || renderedSettingsVisible != settingsVisible) return false
        // 设置页不是网格,不做原地更新;搜索面板内已出结果时允许原地刷新(查询不变)。
        if (settingsVisible) return false
        if (searchVisible && previous.query != state.query) return false
        if (previous.playing != null || previous.selected != null || state.playing != null || state.selected != null) return false
        if (previous.items.isEmpty() || state.items.isEmpty()) return false
        if (previous.query != state.query ||
            previous.categories != state.categories ||
            previous.selectedCategoryId != state.selectedCategoryId ||
            previous.loading != state.loading ||
            previous.autoRetrying != state.autoRetrying ||
            previous.error != state.error
        ) {
            return false
        }

        adapter.setData(
            newItems = state.items,
            newCanLoadMore = state.canLoadMore,
            newLoadingMore = state.loadingMore,
            newLoadMoreError = state.loadMoreError,
            focusTarget = null,
        )
        prefetchVisibleHomeDetails(state.items.take(gridColumns() * 2))
        return true
    }


    internal fun TextView.setTextIfChanged(value: String) {
        if (text?.toString() == value) {
            pendingTextUpdates.remove(this)
            return
        }
        if (isInLayout) {
            pendingTextUpdates[this] = value
            post {
                val pending = pendingTextUpdates.remove(this@setTextIfChanged) ?: return@post
                if (text?.toString() != pending) {
                    text = pending
                }
            }
        } else {
            pendingTextUpdates.remove(this)
            text = value
        }
    }

    // TV 设计密度:以 Android TV 标准设计画布 960×540dp(1080p=xhdpi)为基准,
    // 用真实像素尺寸反推有效密度,使布局尺寸与字号只取决于真实分辨率比例,
    // 不受设备上报 density 影响。在正确上报的 1080p 设备上结果等于系统 density(2.0),
    // 因此对规范设备零副作用;在误报 density 的电视/盒子上则自动校正,
    // 让全部页面在 720p/1080p/4K 上保持一致的 10ft 视觉比例与可读性。
    internal val tvDensity: Float
        get() {
            val metrics = resources.displayMetrics
            val byHeight = metrics.heightPixels / 540f
            val byWidth = metrics.widthPixels / 960f
            val derived = minOf(byHeight, byWidth)
            return if (derived.isFinite() && derived > 0f) derived else metrics.density
        }
}

/** 被推迟的更新失败提示:message 给用户看,retry 与该失败阶段匹配(检查/下载/安装)。 */
private data class PendingUpdateFailure(val message: String, val retry: () -> Unit)
