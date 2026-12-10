package com.example.mediacenter.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 更新包地址同源校验(与新版 validateApkUrlHost 同口径):https + 同 host,基址未知 fail-closed。 */
class ApkUrlValidationTest {

    @Test
    fun `同host的https地址放行`() {
        assertNull(
            apkUrlRejectionReason("media.chaoset.com", "https://media.chaoset.com/api/v1/app/download/v2.apk"),
        )
        // host 大小写不一致也应放行。
        assertNull(apkUrlRejectionReason("MEDIA.ChaoSet.COM", "https://media.chaoset.com/a.apk"))
    }

    @Test
    fun `基址host未知时fail-closed拒绝`() {
        assertEquals("api base url host unknown", apkUrlRejectionReason(null, "https://media.chaoset.com/a.apk"))
        assertEquals("api base url host unknown", apkUrlRejectionReason("", "https://media.chaoset.com/a.apk"))
    }

    @Test
    fun `非https一律拒绝`() {
        assertEquals("apk url scheme is not https", apkUrlRejectionReason("media.chaoset.com", "http://media.chaoset.com/a.apk"))
        assertEquals("apk url scheme is not https", apkUrlRejectionReason("media.chaoset.com", "ftp://media.chaoset.com/a.apk"))
    }

    @Test
    fun `异host拒绝(防302投毒绕过)`() {
        assertEquals("apk url host mismatch", apkUrlRejectionReason("media.chaoset.com", "https://evil.example.com/a.apk"))
    }
}
