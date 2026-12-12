package com.example.mediacenter.ui

import com.example.mediacenter.data.PlaybackOption

/**
 * 自适应清晰度判定(纯逻辑,便于单测)。单位:码率与带宽都是 Kbit/s。
 *
 * 决策只依赖服务端下发的 bitrateKbps:B 站等没有该字段(为 0)时全部返回 null,
 * 客户端行为与改动前完全一致。
 */
internal object AdaptiveQuality {
    // 起播余量:需要 1.3 倍码率的可用带宽,避免一起播就卡。
    const val INITIAL_HEADROOM = 1.3
    // 升档余量:比起播更保守,减少「刚升上去又卡」的来回跳。
    const val UPGRADE_HEADROOM = 1.45
    // 低于当前码率的 85% 视为撑不住,主动降档。
    const val DOWNGRADE_RATIO = 0.85

    /**
     * 起播选档:在 qn <= [maxQn] 里挑「码率×1.3 <= 估计带宽」的最高档;
     * 连最低档都撑不住时仍返回最低档(总比必败的高档先转圈好)。
     * 无可评估码率(全为 0)或带宽未知时返回 null,调用方保持原逻辑。
     */
    fun initialOption(
        options: List<PlaybackOption>,
        estimateKbps: Long,
        maxQn: Int,
    ): PlaybackOption? {
        if (estimateKbps <= 0) return null
        val candidates = options
            .filter { it.bitrateKbps > 0 && it.qn in 1..maxQn }
            .sortedByDescending { it.qn }
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it.bitrateKbps * INITIAL_HEADROOM <= estimateKbps }
            ?: candidates.last()
    }

    /**
     * 升档目标:比当前档高、且「码率×1.45 <= 估计带宽」的**最低**一档;
     * 逐档升而不是一步到顶,升档造成的重建/缓冲更小。无可用目标返回 null。
     */
    fun upgradeTarget(
        options: List<PlaybackOption>,
        currentQn: Int,
        estimateKbps: Long,
    ): PlaybackOption? {
        if (estimateKbps <= 0 || currentQn <= 0) return null
        return options
            .filter { it.bitrateKbps > 0 && it.qn > currentQn }
            .sortedBy { it.qn }
            .firstOrNull { it.bitrateKbps * UPGRADE_HEADROOM <= estimateKbps }
    }

    /** 降档目标:比当前档低的最高一档;没有更低档返回 null。 */
    fun lowerOption(options: List<PlaybackOption>, currentQn: Int): PlaybackOption? =
        options.filter { it.bitrateKbps > 0 && it.qn in 1 until currentQn }.maxByOrNull { it.qn }

    /** 当前档码率明显超出可用带宽(network 撑不住),应主动降档。 */
    fun shouldDowngrade(current: PlaybackOption, estimateKbps: Long): Boolean =
        estimateKbps > 0 && current.bitrateKbps > 0 &&
            estimateKbps < current.bitrateKbps * DOWNGRADE_RATIO
}
