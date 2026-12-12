package com.example.mediacenter.data

import android.content.Context
import androidx.core.content.edit

/**
 * 播放带宽估计的纯逻辑(不依赖 Android,便于单测)。
 *
 * 入参单位统一为 Kbit/s;样本来自 ExoPlayer 的带宽计(bit/s 除以 1000)。
 * 与 legacy 变体(media_app_legacy/data/BandwidthStore.kt)同口径,两端行为一致。
 */
object BandwidthHistoryCore {
    // 指数滑动平均权重:新样本占 40%,避免单次抖动把估计拉飞。
    private const val ALPHA = 0.4
    // 低于 50Kbit/s 的样本视为无效(测量噪声/暂停时的空转估计),不参与估计。
    // 门槛不能太高:弱网(实测出口 ~30KB/s)下带宽计会给出几百甚至几十 Kbit/s 的
    // 估计,门槛 200 会让「正需要自适应的场景」恰好没有样本。
    const val MIN_USABLE_KBPS = 50L

    /** 新估计 = 旧估计*(1-ALPHA) + 样本*ALPHA;首次(旧值不可用)直接取样本。 */
    fun nextEstimate(previousKbps: Long, sampleKbps: Long): Long {
        if (sampleKbps < MIN_USABLE_KBPS) return previousKbps.coerceAtLeast(0)
        if (previousKbps < MIN_USABLE_KBPS) return sampleKbps
        return (previousKbps * (1.0 - ALPHA) + sampleKbps * ALPHA).toLong().coerceAtLeast(MIN_USABLE_KBPS)
    }
}

/**
 * 带宽估计的跨会话记忆:起播时还不知道当前带宽,用上一次播放的估计来选初始档位。
 * 与断点续播同风格的 object + Context 入参;键名与 legacy 相同
 * (playback_bandwidth_kbps),同一台设备两变体口径一致(数据本身按应用隔离)。
 * 单值即可,不做多 provider 区分——同一台电视同一出口。
 */
object BandwidthStore {
    // 与 MediaRepositoryHolder 同库(media_prefs):应用启动预热仓库时该
    // SharedPreferences 文件已被加载,起播读估计不会在主线程同步读盘。
    private const val PREFS_NAME = "media_prefs"
    private const val KEY_ESTIMATE_KBPS = "playback_bandwidth_kbps"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 读上次估计(Kbit/s);没有记录返回 0。 */
    fun load(context: Context): Long =
        prefs(context).getLong(KEY_ESTIMATE_KBPS, 0L).coerceAtLeast(0L)

    /** 保存当前估计(Kbit/s);EMA 由 [BandwidthHistoryCore] 在调用方算好后传入。 */
    fun saveEstimate(context: Context, estimateKbps: Long) {
        if (estimateKbps <= 0) return
        prefs(context).edit { putLong(KEY_ESTIMATE_KBPS, estimateKbps) }
    }
}
