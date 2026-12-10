package com.example.mediacenter.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WBI 编码规范化与 HTTP 瞬时错误分类(均与新版 media_app 同口径)。 */
class WbiAndHttpTest {

    @Test
    fun `WBI编码空格变%20且保留波浪号`() {
        assertEquals("a%20b~c", encodeWbiValue("a b~c"))
        // 字面加号被 URLEncoder 编成 %2B,不应被空格替换误伤。
        assertEquals("a%2Bb", encodeWbiValue("a+b"))
    }

    @Test
    fun `429限流不算瞬时错误`() {
        // 服务端 1 分钟固定窗口限流:500ms/1500ms 即时重试必然继续 429,只放大请求数。
        assertFalse(429.isTransientHttpStatusCode())
        assertTrue(408.isTransientHttpStatusCode())
        assertTrue(425.isTransientHttpStatusCode())
        assertTrue(503.isTransientHttpStatusCode())
        assertFalse(404.isTransientHttpStatusCode())
    }
}
