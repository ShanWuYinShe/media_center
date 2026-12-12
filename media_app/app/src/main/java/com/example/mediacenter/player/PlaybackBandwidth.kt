package com.example.mediacenter.player

import androidx.media3.exoplayer.upstream.BandwidthMeter

/**
 * 服务进程内 ExoPlayer 带宽计的桥接:播放页经 MediaController 驱动播放,
 * 而 MediaController 只实现 Player 接口、没有 bandwidthMeter,页面侧读不到
 * bitrateEstimate。PlaybackService 与播放页同进程(清单未声明 android:process),
 * 服务创建播放器时把注入 ExoPlayer.Builder 的 BandwidthMeter 注册进来,
 * 页面同步读取即可,
 * 不必为单个 Long 数值走 SessionCommand 的异步往返。
 */
internal object PlaybackBandwidth {
    @Volatile
    private var meter: BandwidthMeter? = null

    fun attach(bandwidthMeter: BandwidthMeter) {
        meter = bandwidthMeter
    }

    fun detach(bandwidthMeter: BandwidthMeter) {
        if (meter === bandwidthMeter) meter = null
    }

    /** 当前带宽估计(Kbit/s);无播放器/未就绪时返回 0,调用方按「未知」处理。 */
    fun estimateKbps(): Long =
        runCatching { meter?.bitrateEstimate ?: 0L }.getOrDefault(0L) / 1000
}
