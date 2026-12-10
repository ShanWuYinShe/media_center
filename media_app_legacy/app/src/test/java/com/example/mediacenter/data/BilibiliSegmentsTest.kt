package com.example.mediacenter.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B 站多段 durl 保留逻辑(与新版 buildPlaybackOptions 同口径):多段全保留供播放器串联。 */
class BilibiliSegmentsTest {

    private fun payload(durls: List<String>, quality: Int = 80): BiliPlayUrlResponse =
        BiliPlayUrlResponse(
            code = 0,
            data = BiliPlayUrlResponse.PlayUrlData(
                quality = quality,
                durl = durls.map { BiliPlayUrlResponse.PlayUrlData.Durl(url = it) },
                acceptQuality = listOf(quality),
                acceptDescription = listOf("1080P"),
            ),
        )

    @Test
    fun `多段durl全量保留到segments且url为第一段`() {
        val options = BilibiliApi().buildPlaybackOptions(
            "BV1test", 0,
            payload(listOf("https://cdn/a.mp4", "https://cdn/b.mp4", "https://cdn/c.mp4")),
        )
        assertEquals(1, options.size)
        assertEquals("https://cdn/a.mp4", options[0].url)
        assertEquals(
            listOf("https://cdn/a.mp4", "https://cdn/b.mp4", "https://cdn/c.mp4"),
            options[0].segments,
        )
    }

    @Test
    fun `单段durl时segments为null`() {
        val options = BilibiliApi().buildPlaybackOptions(
            "BV1test", 0, payload(listOf("https://cdn/only.mp4")),
        )
        assertEquals("https://cdn/only.mp4", options[0].url)
        assertNull(options[0].segments)
    }

    @Test
    fun `空URL与重复分片被过滤去重保序`() {
        val options = BilibiliApi().buildPlaybackOptions(
            "BV1test", 0,
            payload(listOf("https://cdn/a.mp4", "", "https://cdn/a.mp4", "https://cdn/b.mp4")),
        )
        assertEquals(listOf("https://cdn/a.mp4", "https://cdn/b.mp4"), options[0].segments)
    }

    @Test
    fun `无可播durl时返回空选项`() {
        val options = BilibiliApi().buildPlaybackOptions("BV1test", 0, payload(listOf("", "  ")))
        assertTrue(options.isEmpty())
    }
}
