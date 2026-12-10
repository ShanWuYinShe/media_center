package com.example.mediacenter.update

import org.junit.Assert.assertThrows
import org.junit.Test

class ValidateApkUrlHostTest {
    private fun assertRejected(apkUrl: String, expectedHost: String? = "media.chaoset.com") {
        assertThrows(IllegalStateException::class.java) {
            validateApkUrlHost(apkUrl, expectedHost)
        }
    }

    @Test
    fun `同 host 的 https 放行且大小写不敏感`() {
        validateApkUrlHost(
            "https://media.chaoset.com/api/v1/app/download?variant=normal",
            "media.chaoset.com",
        )
        validateApkUrlHost("https://MEDIA.Chaoset.COM/app.apk", "media.chaoset.com")
    }

    @Test
    fun `异 host 拒绝`() {
        assertRejected("https://evil.example.com/app.apk")
        assertRejected("https://media.chaoset.com.evil.example.com/app.apk")
    }

    @Test
    fun `非 https 拒绝`() {
        assertRejected("http://media.chaoset.com/app.apk")
        assertRejected("ftp://media.chaoset.com/app.apk")
    }

    @Test
    fun `host 为 null 时拒绝`() {
        assertRejected("https:///app.apk")
        assertRejected("https:app.apk")
    }

    @Test
    fun `参照 host 缺失时拒绝`() {
        assertRejected("https://media.chaoset.com/app.apk", null)
        assertRejected("https://media.chaoset.com/app.apk", "")
    }

    @Test
    fun `畸形 URL 拒绝`() {
        assertRejected("https://exa mple.com/app.apk")
        assertRejected("://media.chaoset.com/app.apk")
    }
}
