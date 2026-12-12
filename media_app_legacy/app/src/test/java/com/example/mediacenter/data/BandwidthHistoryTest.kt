package com.example.mediacenter.data

import org.junit.Assert.assertEquals
import org.junit.Test

class BandwidthHistoryTest {
    @Test
    fun firstSampleBecomesEstimate() {
        assertEquals(5_000L, BandwidthHistoryCore.nextEstimate(previousKbps = 0, sampleKbps = 5_000))
    }

    @Test
    fun smoothsSuddenSpike() {
        // 旧估计 2000,新样本 6000 → 2000*0.6 + 6000*0.4 = 3600。
        assertEquals(3_600L, BandwidthHistoryCore.nextEstimate(previousKbps = 2_000, sampleKbps = 6_000))
        // 反向:6000 掉到 2000 → 6000*0.6 + 2000*0.4 = 4400。
        assertEquals(4_400L, BandwidthHistoryCore.nextEstimate(previousKbps = 6_000, sampleKbps = 2_000))
    }

    @Test
    fun ignoresUnusableSamples() {
        // 下限 50Kbit/s:低于它的样本(暂停/空转时的估计)丢弃;边界值本身可用。
        assertEquals(0L, BandwidthHistoryCore.nextEstimate(previousKbps = 0, sampleKbps = 10))
        assertEquals(3_000L, BandwidthHistoryCore.nextEstimate(previousKbps = 3_000, sampleKbps = 10))
        assertEquals(50L, BandwidthHistoryCore.nextEstimate(previousKbps = 0, sampleKbps = 50))
    }
}
