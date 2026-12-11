package com.example.mediacenter.ui

import com.example.mediacenter.data.PlaybackOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QualitySwitchTest {
    private fun option(qn: Int, url: String = "https://example.com/$qn") =
        PlaybackOption(id = "yt-$qn", kind = "vod", label = "$qn P", url = url, qn = qn)

    @Test
    fun reusesYoutubeOptionByQn() {
        val options = listOf(option(1080), option(720))
        val reused = QualitySwitch.reuseTarget("youtube", options, targetQn = 720)
        assertEquals(720, reused?.qn)
    }

    @Test
    fun doesNotReuseForBilibili() {
        // B 站每档 durl 要按 qn 单独请求 playurl,复用会播错档。
        val options = listOf(option(1080))
        assertNull(QualitySwitch.reuseTarget("bilibili", options, targetQn = 1080))
    }

    @Test
    fun doesNotReuseWhenQnMissingOrBlank() {
        assertNull("目标档不在已解析列表里", QualitySwitch.reuseTarget("youtube", listOf(option(1080)), targetQn = 480))
        assertNull("占位档位(空直链)不可复用", QualitySwitch.reuseTarget("youtube", listOf(option(1080, url = "")), targetQn = 1080))
        assertNull("qn 非法", QualitySwitch.reuseTarget("youtube", listOf(option(1080)), targetQn = 0))
    }
}
