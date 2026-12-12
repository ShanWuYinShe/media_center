package com.example.mediacenter.data

import android.content.Context
import androidx.core.content.edit

/**
 * 播放带宽估计的纯逻辑(不依赖 Android,便于单测)。
 *
 * 入参单位统一为 Kbit/s;样本来自 ExoPlayer 的带宽计(uint64 的 bit/s 除以 1000)。
 */
object BandwidthHistoryCore {
    // 指数滑动平均权重:新样本占 40%,避免单次抖动把估计拉飞。
    private const val ALPHA = 0.4
    // 低于 50Kbit/s 的样本视为无效(测量噪声/暂停时的空转估计),不参与估计。
    // 门槛不能太高:弱网(实测出口 ~30KB/s)下带宽计会给出几百甚至几十 Kbit/s 的
    // 估计,门槛 200 会让「正需要自适应的场景」恰好没有样本。
    const val MIN_USABLE_KBPS = 50L

    /** 新估计 = 旧估计*(1-ALPHA) + 样本*ALPHA;首次(旧值<=0)直接取样本。 */
    fun nextEstimate(previousKbps: Long, sampleKbps: Long): Long {
        if (sampleKbps < MIN_USABLE_KBPS) return previousKbps.coerceAtLeast(0)
        if (previousKbps < MIN_USABLE_KBPS) return sampleKbps
        return (previousKbps * (1.0 - ALPHA) + sampleKbps * ALPHA).toLong().coerceAtLeast(MIN_USABLE_KBPS)
    }
}

/**
 * 带宽估计的跨会话记忆:起播时还不知道当前带宽,用上一次播放的估计来选初始档位。
 * 键与断点/设置同库(media_prefs),单值即可,不做多 provider 区分——同一台电视同一出口。
 */
class BandwidthStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 读上次估计(Kbit/s);没有记录返回 0。 */
    fun load(): Long = prefs.getLong(KEY_ESTIMATE_KBPS, 0L).coerceAtLeast(0L)

    /** 记录新样本(内部做 EMA,与 [BandwidthHistoryCore] 同口径)。 */
    fun record(sampleKbps: Long) {
        val next = BandwidthHistoryCore.nextEstimate(load(), sampleKbps)
        if (next > 0) prefs.edit { putLong(KEY_ESTIMATE_KBPS, next) }
    }

    private companion object {
        const val PREFS_NAME = "media_prefs"
        const val KEY_ESTIMATE_KBPS = "playback_bandwidth_kbps"
    }
}
