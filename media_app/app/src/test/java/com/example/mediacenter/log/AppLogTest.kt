package com.example.mediacenter.log

import org.junit.Assert.assertEquals
import org.junit.Test

class AppLogTest {
    @Test
    fun `bilibili CDN 签名参数全部脱敏`() {
        val url = "https://upos-sz.example.com/x.mp4?e=ig8everse&deadline=1893456000&upsig=SECRET&trid=abc&orderid=xyz&auth_key=key-1"
        assertEquals(
            "https://upos-sz.example.com/x.mp4?e=***&deadline=***&upsig=***&trid=***&orderid=***&auth_key=***",
            AppLog.redact(url),
        )
    }

    @Test
    fun `googlevideo expire 与 sig 脱敏且普通参数保留`() {
        assertEquals(
            "https://rr.example.com/videoplayback?expire=***&sig=***&itag=137",
            AppLog.redact("https://rr.example.com/videoplayback?expire=1893456000&sig=SIG&itag=137"),
        )
    }

    @Test
    fun `WBI 签名参数脱敏且业务参数保留`() {
        assertEquals(
            "https://api.bilibili.com/x/player/wbi/playurl?bvid=BV1&wts=***&w_rid=***&qn=80",
            AppLog.redact("https://api.bilibili.com/x/player/wbi/playurl?bvid=BV1&wts=1893456000&w_rid=abc123&qn=80"),
        )
    }

    @Test
    fun `无敏感参数的文本原样保留`() {
        val text = "GET https://example.com/list?page=2&title=abc done"
        assertEquals(text, AppLog.redact(text))
    }

    @Test
    fun `redactUrl 丢弃整个查询串`() {
        assertEquals(
            "https://cdn.example.com/a.mp4?…",
            AppLog.redactUrl("https://cdn.example.com/a.mp4?upsig=SECRET&deadline=1"),
        )
        assertEquals("https://cdn.example.com/a.mp4", AppLog.redactUrl("https://cdn.example.com/a.mp4"))
        assertEquals("<none>", AppLog.redactUrl(null))
        assertEquals("<none>", AppLog.redactUrl("  "))
    }
}
