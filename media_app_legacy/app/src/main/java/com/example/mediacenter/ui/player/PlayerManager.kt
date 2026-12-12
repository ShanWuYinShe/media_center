package com.example.mediacenter.ui.player

import android.view.WindowManager
import android.widget.FrameLayout
import android.view.Gravity
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.video.VideoSize
import com.example.mediacenter.MainActivity
import com.example.mediacenter.data.PlaybackPositionStore
import com.example.mediacenter.data.WatchHistory
import com.example.mediacenter.data.playbackStorageKey
import com.example.mediacenter.log.AppLog
import com.example.mediacenter.ui.config.PlaybackStabilityResetMs

internal fun MainActivity.releasePlayer() {
        cancelPlaybackStabilityReset()
        cancelBandwidthSampling()
        // 释放播放器前保存播放位置，所有非零进度都保存。
        val pos = player?.currentPosition ?: 0L
        player?.release()
        if (pos > 0L) savePlaybackPosition(pos)
        player = null
        currentPlayerUrl = null
        playerSurface = null
        playerScreen = null
        hidePlayerControlsAction = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // 播放进度持久化，方便下次续播。断点只写 PlaybackPositionStore(按 videoId#page
    // 组合的 storageKey),旧的 playback/pos_<optionId> 键不再写入——它按 option id 存,
    // 切清晰度后 id 变化读不到,而「从头播放」清理时 option id 又已为 null,导致
    // 删不干净、仍从旧位置续播。
internal fun MainActivity.savePlaybackPosition(pos: Long) {
        val videoId = currentState.playingVideo?.id ?: currentState.selected?.id
        val pages = currentState.currentPages
        val page = pages?.currentPage ?: 0
        if (!videoId.isNullOrBlank()) {
            val storageKey = playbackStorageKey(videoId, page)
            PlaybackPositionStore.save(this, storageKey, pos)
            val offsetSec = pages?.pageDurations?.take(page)?.sum() ?: 0L
            val totalPageSec = pages?.pageDurations?.sum() ?: 0L
            val duration = player?.duration?.takeIf { it > 0 }
                ?: (currentState.selected?.durationSeconds?.let { it * 1000L } ?: 0L)
            WatchHistory.updatePosition(
                this,
                videoId,
                offsetSec + pos / 1000L,
                if (totalPageSec > 0) totalPageSec else duration / 1000L,
                page,
            )
        }
        AppLog.i("Player", "saved position $pos for video=$videoId page=$page")
    }

    /**
     * 读取断点:PlaybackPositionStore 是唯一事实源。
     * durationMs > 0 时让「距结尾不足 15s 视为看完」(TAIL_IGNORE)生效,看完的
     * 视频不再从片尾续播。
     */
    internal fun MainActivity.loadPlaybackPositionFor(
        videoId: String,
        page: Int = 0,
        durationMs: Long = 0L,
    ): Long =
        PlaybackPositionStore.resumePosition(this, playbackStorageKey(videoId, page), durationMs)

    internal fun MainActivity.loadPlaybackPosition(): Long {
        val videoId = currentState.playingVideo?.id ?: currentState.selected?.id
        val page = currentState.currentPages?.currentPage ?: 0
        if (!videoId.isNullOrBlank()) {
            // 多P按当前页时长判断是否看完,单P回退到详情时长
            val durationMs = (currentState.currentPages?.currentPageDurationSeconds
                ?: currentState.selected?.durationSeconds ?: 0L) * 1000L
            val pos = loadPlaybackPositionFor(videoId, page, durationMs)
            if (pos > 0L) return pos
        }
        return 0L
    }
internal fun MainActivity.applyPlayerVideoRotation() {
        val surface = playerSurface?.playerView
        val parent = surface?.parent as? FrameLayout
        if (surface != null && parent != null) {
            val parentWidth = parent.width
            val parentHeight = parent.height
            if (parentWidth > 0 && parentHeight > 0) {
                val swapSize = playerVideoRotationDegrees % 180 != 0
                val targetWidth = if (swapSize) parentHeight else parentWidth
                val targetHeight = if (swapSize) parentWidth else parentHeight
                val params = (surface.layoutParams as? FrameLayout.LayoutParams)
                    ?: FrameLayout.LayoutParams(targetWidth, targetHeight, Gravity.CENTER)
                if (params.width != targetWidth ||
                    params.height != targetHeight ||
                    params.gravity != Gravity.CENTER
                ) {
                    params.width = targetWidth
                    params.height = targetHeight
                    params.gravity = Gravity.CENTER
                    surface.layoutParams = params
                }
                surface.rotation = playerVideoRotationDegrees.toFloat()
            }
        }
    }

    // 用户用长按 OK / MENU 在旋转角度间切换;标记为手动选择,后续不再被自动检测覆盖。
internal fun MainActivity.togglePlayerOrientation() {
        playerVideoRotationDegrees = nextManualVideoRotation(playerVideoRotationDegrees)
        playerVideoRotationUserSet = true
        AppLog.i("PlayerKey", "togglePlayerOrientation -> rotation=$playerVideoRotationDegrees")
        applyPlayerVideoRotation()
    }

    // 根据视频真实分辨率自动判定:竖向编码的视频在 TV 上默认旋转 90 度横看;
    // 若流本身带有未应用的旋转元数据,优先使用元数据角度。用户手动选择过则不覆盖。
internal fun MainActivity.autoDetectPlayerVideoRotation(videoSize: VideoSize) {
        if (playerVideoRotationUserSet) return
        @Suppress("DEPRECATION")
        val metadataRotation = normalizeVideoRotation(videoSize.unappliedRotationDegrees)
        val displayWidth = videoSize.width * videoSize.pixelWidthHeightRatio
        val detectedRotation = if (metadataRotation != 0) {
            metadataRotation
        } else if (videoSize.height > displayWidth) {
            90
        } else {
            0
        }
        if (detectedRotation != playerVideoRotationDegrees) {
            playerVideoRotationDegrees = detectedRotation
            applyPlayerVideoRotation()
        }
    }

internal fun MainActivity.nextManualVideoRotation(currentDegrees: Int): Int {
        return when (normalizeVideoRotation(currentDegrees)) {
            0 -> 90
            90 -> 270
            270 -> 180
            else -> 0
        }
    }

internal fun MainActivity.normalizeVideoRotation(degrees: Int): Int {
        val normalized = ((degrees % 360) + 360) % 360
        return when (normalized) {
            90, 180, 270 -> normalized
            else -> 0
        }
    }

    // STATE_READY 后启动稳定计时:延迟 [PlaybackStabilityResetMs] 后,若仍在顺畅播放
    // 同一条流,则通知 ViewModel 这条流确实可用、重置恢复额度。任何失败/结束/缓冲
    // 或重建播放器都会取消该计时,从而不会被“就绪即失败”的流误判为稳定。
internal fun MainActivity.schedulePlaybackStabilityReset(streamId: String) {
        cancelPlaybackStabilityReset()
        val runnable = Runnable {
            playbackStabilityRunnable = null
            val activePlayer = player
            if (activePlayer != null &&
                activePlayer.playbackState == Player.STATE_READY &&
                activePlayer.playWhenReady
            ) {
                AppLog.i("Player", "stream $streamId stable for ${PlaybackStabilityResetMs}ms")
                viewModel.playbackSustained(streamId)
            }
        }
        playbackStabilityRunnable = runnable
        root.postDelayed(runnable, PlaybackStabilityResetMs)
    }

internal fun MainActivity.cancelPlaybackStabilityReset() {
        playbackStabilityRunnable?.let { root.removeCallbacks(it) }
        playbackStabilityRunnable = null
    }

    // 播放中周期性采样 ExoPlayer 的带宽估计,喂给 ViewModel 做自适应升/降档。
    // 只在 READY 且 playWhenReady 时采样:缓冲/暂停期间的估计没有参考价值。
    // 缓冲深度一并带上——切档要重建播放器,浅缓冲时切会看到转圈。
    internal fun MainActivity.scheduleBandwidthSampling() {
        cancelBandwidthSampling()
        val runnable = object : Runnable {
            override fun run() {
                val activePlayer = player
                if (activePlayer == null) {
                    bandwidthSamplingRunnable = null
                    return
                }
                // 只要还在播放器里就继续采样:慢链路下大部分时间处于 BUFFERING,
                // 一旦在缓冲时停掉采样,带宽估计永远建不起来(实测问题)。
                // 是否把样本交给 ViewModel 做调档,由 READY + playWhenReady 决定。
                // 只要用户在看(playWhenReady 且未结束/未空闲)就采样:弱网大部分时间在
                // BUFFERING,只在 READY 采样会让带宽估计永远是 0,起播自适应永远不触发。
                val state = activePlayer.playbackState
                val watching = activePlayer.playWhenReady &&
                    state != Player.STATE_IDLE &&
                    state != Player.STATE_ENDED
                if (watching) {
                    // ExoPlayer 2.x 接口不暴露带宽计:读 Builder 里注入的那个实例。
                    val estimateKbps = playbackBandwidthMeter.bitrateEstimate / 1000
                    val bufferedMs = (activePlayer.bufferedPosition - activePlayer.currentPosition).coerceAtLeast(0L)
                    val ready = state == Player.STATE_READY && activePlayer.playWhenReady
                    if (estimateKbps > 0) {
                        viewModel.onBandwidthSample(estimateKbps, bufferedMs, canSwitch = ready)
                    }
                }
                root.postDelayed(this, BandwidthSampleIntervalMs)
            }
        }
        bandwidthSamplingRunnable = runnable
        root.postDelayed(runnable, BandwidthSampleIntervalMs)
    }

    internal fun MainActivity.cancelBandwidthSampling() {
        bandwidthSamplingRunnable?.let { root.removeCallbacks(it) }
        bandwidthSamplingRunnable = null
    }
// 带宽采样间隔:8s 一次,既够快跟上链路变化,也不会太密而误判(切档本身有 20s 冷却)。
private const val BandwidthSampleIntervalMs = 8_000L
