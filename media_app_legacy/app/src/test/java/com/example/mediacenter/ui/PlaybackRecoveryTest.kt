package com.example.mediacenter.ui

import com.example.mediacenter.data.PlaybackOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackRecoveryTest {
    private fun option(qn: Int) =
        PlaybackOption(id = "yt-$qn", kind = "vod", label = "$qn P", url = "https://example.com/$qn", qn = qn)

    // 服务端按清晰度降序返回 1080/720/480/360。
    private val options = listOf(option(1080), option(720), option(480), option(360))

    @Test
    fun firstAttemptRetriesSameQuality() {
        assertEquals(1080, PlaybackRecovery.candidate(options, "yt-1080", 1080, 1)?.qn)
    }

    @Test
    fun laterAttemptsStepDownOneQuality() {
        assertEquals(720, PlaybackRecovery.candidate(options, "yt-1080", 1080, 2)?.qn)
        assertEquals(480, PlaybackRecovery.candidate(options, "yt-720", 720, 2)?.qn)
        assertEquals(360, PlaybackRecovery.candidate(options, "yt-480", 480, 2)?.qn)
    }

    @Test
    fun staysAtLowestQuality() {
        assertEquals("已是最低档不应上跳", 360, PlaybackRecovery.candidate(options, "yt-360", 360, 2)?.qn)
    }

    @Test
    fun fallsBackWhenSameQualityVanished() {
        // 失败档已不在新解析结果里:取不高于它的最高档。
        val fresh = listOf(option(720), option(480))
        assertEquals(720, PlaybackRecovery.candidate(fresh, "yt-1080", 1080, 1)?.qn)
    }

    @Test
    fun handlesUnknownQnAndEmptyList() {
        assertNull(PlaybackRecovery.candidate(emptyList(), "yt-1080", 1080, 1))
        assertEquals(1080, PlaybackRecovery.candidate(options, "yt-1080", 0, 1)?.qn)
        assertEquals(360, PlaybackRecovery.candidate(options, "unknown", 0, 2)?.qn)
    }
}
