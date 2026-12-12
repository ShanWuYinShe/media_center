package com.example.mediacenter.ui

import com.example.mediacenter.data.PlaybackOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveQualityTest {
    // 服务端按清晰度降序下发,码率取常见值:2160≈16000、1080≈4500、720≈2600、480≈1300、360≈800。
    private fun option(qn: Int, kbps: Int) =
        PlaybackOption(id = "yt-$qn", kind = "vod", label = "$qn P", url = "https://example.com/$qn", qn = qn, bitrateKbps = kbps)

    private val options = listOf(
        option(2160, 16_000),
        option(1080, 4_500),
        option(720, 2_600),
        option(480, 1_300),
        option(360, 800),
    )

    @Test
    fun initialPicksHighestAffordableWithinCap() {
        // 带宽 10Mbps:720P(2600×1.3=3380)可播,1080P 也够但超出起播上限 720。
        assertEquals(720, AdaptiveQuality.initialOption(options, estimateKbps = 10_000, maxQn = 720)?.qn)
    }

    @Test
    fun initialDropsOnSlowLink() {
        // 3Mbps:720P 需要 3380,不够;480P 需要 1690,够。
        assertEquals(480, AdaptiveQuality.initialOption(options, estimateKbps = 3_000, maxQn = 720)?.qn)
        // 4Mbps:720P 的 3380 已够 → 起播直接 720P。
        assertEquals(720, AdaptiveQuality.initialOption(options, estimateKbps = 4_000, maxQn = 720)?.qn)
        // 1.5Mbps:只有 360P(1040)接近,480P 不够 → 仍然给最低档而不是必败的高档。
        assertEquals(360, AdaptiveQuality.initialOption(options, estimateKbps = 1_500, maxQn = 720)?.qn)
        assertEquals(360, AdaptiveQuality.initialOption(options, estimateKbps = 900, maxQn = 720)?.qn)
    }

    @Test
    fun initialReturnsNullWithoutData() {
        assertNull("带宽未知", AdaptiveQuality.initialOption(options, estimateKbps = 0, maxQn = 720))
        val noBitrate = listOf(option(720, 0), option(360, 0))
        assertNull("码率未知(如 B 站)", AdaptiveQuality.initialOption(noBitrate, estimateKbps = 10_000, maxQn = 720))
    }

    @Test
    fun upgradeStepsOneQualityAtATime() {
        // 当前 480P,带宽 10Mbps:下一档 720P(2600×1.45=3770)可升,不会一步跳到 2160。
        assertEquals(720, AdaptiveQuality.upgradeTarget(options, currentQn = 480, estimateKbps = 10_000)?.qn)
        // 当前 720P、带宽 7Mbps:1080P 需要 6525,可升。
        assertEquals(1080, AdaptiveQuality.upgradeTarget(options, currentQn = 720, estimateKbps = 7_000)?.qn)
        // 带宽 5Mbps:1080P 不够(6525),没有可升目标。
        assertNull(AdaptiveQuality.upgradeTarget(options, currentQn = 720, estimateKbps = 5_000))
        // 已是最低档时,下一档 480P 需要 1885。
        assertEquals(480, AdaptiveQuality.upgradeTarget(options, currentQn = 360, estimateKbps = 2_000)?.qn)
    }

    @Test
    fun lowerOptionAndDowngradeSignal() {
        assertEquals(720, AdaptiveQuality.lowerOption(options, currentQn = 1080)?.qn)
        assertEquals(360, AdaptiveQuality.lowerOption(options, currentQn = 480)?.qn)
        assertNull("已在最低档", AdaptiveQuality.lowerOption(options, currentQn = 360))

        val current1080 = option(1080, 4_500)
        assertTrue("3Mbps 撑不住 1080P(4500×0.85=3825)", AdaptiveQuality.shouldDowngrade(current1080, 3_000))
        assertTrue("码率未知不降档", !AdaptiveQuality.shouldDowngrade(option(1080, 0), 3_000))
        assertTrue("带宽未知不降档", !AdaptiveQuality.shouldDowngrade(current1080, 0))
        assertTrue("6Mbps 足够", !AdaptiveQuality.shouldDowngrade(current1080, 6_000))
    }
}
