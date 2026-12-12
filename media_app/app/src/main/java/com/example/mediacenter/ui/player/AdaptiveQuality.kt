package com.example.mediacenter.ui.player

import com.example.mediacenter.data.PlaybackOption

/**
 * 自适应清晰度判定(纯逻辑,便于单测)。单位:码率与带宽都是 Kbit/s。
 *
 * 决策只依赖服务端下发的 bitrateKbps:B 站等没有该字段(为 0)时全部返回 null,
 * 客户端行为与改动前完全一致。与 legacy 变体(ui/AdaptiveQuality.kt)同口径:
 * 起播余量 1.3、升档余量 1.45、降档阈值 0.85,两端行为保持一致。
 */
internal object AdaptiveQuality {
    // 起播余量:需要 1.3 倍码率的可用带宽,避免一起播就卡。
    const val INITIAL_HEADROOM = 1.3
    // 升档余量:比起播更保守,减少「刚升上去又卡」的来回跳。
    const val UPGRADE_HEADROOM = 1.45
    // 低于当前码率的 85% 视为撑不住,主动降档。
    const val DOWNGRADE_RATIO = 0.85
    // 自动升降档的最小间隔:一次切档播放器要重新加载,过密会让人感觉一直在抖。
    const val AUTO_SWITCH_COOLDOWN_MS = 20_000L
    // 升档前要求的最小缓冲:低于这个值时切档转圈最容易被看到(降档不受此限)。
    const val AUTO_SWITCH_MIN_BUFFERED_MS = 4_000L

    /**
     * 起播选档:在 qn <= [maxQn] 里挑「码率×1.3 <= 估计带宽」的最高档;
     * 连最低档都撑不住时仍返回最低档(总比必败的高档先转圈好)。
     * 无可评估码率(全为 0)或带宽未知时返回 null,调用方保持原逻辑。
     * [maxQn] 沿用播放页既有的自动选档上限(见 PlaybackTuning.maxInitialQualityQn)。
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

    /** 当前档码率明显超出可用带宽(网络撑不住),应主动降档。 */
    fun shouldDowngrade(current: PlaybackOption, estimateKbps: Long): Boolean =
        estimateKbps > 0 && current.bitrateKbps > 0 &&
            estimateKbps < current.bitrateKbps * DOWNGRADE_RATIO

    /**
     * 一次带宽采样后的自动切档决策(纯逻辑):带宽足够升一档就升(逐档、带余量、
     * 带冷却),明显不足则降一档。与 legacy 的 onBandwidthSample 决策顺序一致:
     * 冷却期内不动作;有升档目标但缓冲不足 4s 时不动作(也不顺带降档);
     * 无升档目标且估计撑不住当前档时才降。返回 null 表示保持当前档。
     *
     * @param nowMs 单调时钟当前值(由调用方注入,便于单测控制冷却窗口)
     * @param lastAutoSwitchAtMs 上次自动切档时刻(从未切过为 0)
     */
    fun autoSwitchTarget(
        options: List<PlaybackOption>,
        current: PlaybackOption,
        estimateKbps: Long,
        bufferedMs: Long,
        nowMs: Long,
        lastAutoSwitchAtMs: Long,
    ): PlaybackOption? {
        if (nowMs - lastAutoSwitchAtMs < AUTO_SWITCH_COOLDOWN_MS) return null
        val upgrade = upgradeTarget(options, current.qn, estimateKbps)
        if (upgrade != null) {
            // 升档需要缓冲垫底:缓冲不足时等到下一个采样点再看,不趁机降档。
            return upgrade.takeIf { bufferedMs >= AUTO_SWITCH_MIN_BUFFERED_MS }
        }
        if (!shouldDowngrade(current, estimateKbps)) return null
        return lowerOption(options, current.qn)
    }
}
