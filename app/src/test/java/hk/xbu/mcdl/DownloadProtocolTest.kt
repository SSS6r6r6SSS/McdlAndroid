package hk.xbu.mcdl

import org.junit.Assert.*
import org.junit.Test

class DownloadProtocolTest {
    private val android = DownloadMeta("be", "stable", "1.21.0", "v8a", "")
    private val windows = android.copy(arch = "win")

    @Test fun dispositionWinsAndPreservesBackup() {
        assertEquals("Minecraft.apk.bak", downloadFilename("attachment; filename=\"Minecraft.apk.bak\"", "https://example.test/45437252%23.bin", android))
        assertEquals("中文+包.apk", downloadFilename("attachment; filename=old.apk; filename*=UTF-8''%E4%B8%AD%E6%96%87%2B%E5%8C%85.apk", "https://example.test/1", android))
        assertEquals("normal.apk", downloadFilename("attachment; filename*=UTF-8''%ZZ; filename=normal.apk", "https://example.test/1", android))
    }
    @Test fun finalUrlAndMetaFallback() {
        assertEquals("actual.msixbundle", downloadFilename(null, "https://example.test/actual.msixbundle?token=secret#fragment", windows))
        assertEquals("Minecraft-be-1.21.0-v8a.apk", downloadFilename(null, "https://example.test/45437252%23.bin", android))
        assertEquals("Minecraft-be-1.21.0-win", downloadFilename(null, "https://example.test/45437252", windows))
        assertEquals("chosen.appx", downloadFilename(null, "https://example.test/1", windows.copy(label = "chosen.appx")))
        assertEquals("safe.apk", downloadFilename("attachment; filename=\"../../safe.apk\"", "https://example.test/1", android))
    }
    @Test fun requestHeadersAndRangeAreConsistent() {
        for (range in listOf(false, true)) {
            val request = fileRequest("https://example.test/file", range)
            assertEquals("https://mcdl.xbu.hk/", request.header("Referer"))
            assertEquals(DOWNLOAD_AGENT, request.header("User-Agent"))
            assertEquals(if (range) "GET" else "HEAD", request.method)
            assertEquals(if (range) "bytes=0-0" else null, request.header("Range"))
            assertNull(request.header("Authorization"))
        }
    }
    @Test fun retryLabelsCountOnlyExtraRetries() {
        for (limit in listOf(0, 1, 3)) {
            val first = DownloadRetry(0, limit)
            assertEquals("第1次失败，共${limit}次重试", first.failureText)
            assertEquals(limit > 0, first.canRetry)
            for (current in 0..limit) {
                val state = DownloadRetry(current, limit)
                assertEquals(current + 1, state.attempt)
                assertEquals(current < limit, state.canRetry)
                if (current > 0) assertEquals("第${current}次重试，共${limit}次重试", state.progressText)
            }
            assertFalse(DownloadRetry(limit, limit).canRetry)
        }
    }
    @Test fun verificationErrorDoesNotDiscardLateSuccessAndCompletesOnce() {
        val session = VerificationAttempt()
        assertTrue(session.acceptsError())
        // 显式错误只展示提示，不关闭当前验证；稍后成功仍可交付。
        assertTrue(session.complete())
        assertFalse(session.complete())
        assertFalse(session.acceptsError())
    }
    @Test fun releasedOrReloadedVerificationIgnoresStaleCallbacks() {
        val previous = VerificationAttempt()
        previous.close()
        assertFalse(previous.complete())
        assertFalse(previous.acceptsError())
        assertTrue(VerificationAttempt().complete())
    }
    @Test fun publicLinksAllowOnlySafeWebAddresses() {
        assertEquals("https://example.test/rules", safePublicUrl("https://example.test/rules"))
        assertEquals("http://example.test/rules", safePublicUrl("http://example.test/rules"))
        assertEquals("https://mcdl.xbu.hk/about", safePublicUrl("/about"))
        for (value in listOf("", "javascript:alert(1)", "data:text/html,test", "intent://example.test",
            "file:///sdcard/test", "mailto:test@example.test", "https://user:pass@example.test/",
            "https://example.test/\nnext", "https://example.test/\\next")) {
            assertNull(value, safePublicUrl(value))
        }
    }
    @Test fun contactConfigurationKeepsOneIconAndRejectsUnsafeImageUrls() {
        val contact = parseContacts("支付宝赞助|支持开发|https://example.test/donate|https://example.test/alipay.png").single()
        assertEquals("支付宝赞助", contact.name)
        assertEquals("https://example.test/alipay.png", contact.icon)
        assertNull(parseContacts("邮箱|test@example.test||").single().icon)
        assertNull(parseContacts("赞助|支持||javascript:alert(1)").single().icon)
        assertNull(parseContacts("赞助|支持||https://user:pass@example.test/icon.png").single().icon)
    }
    @Test fun websiteFieldStructure() {
        assertEquals(listOf("ARMv7" to "说明|保留"), parsePairs("\nARMv7|说明|保留\n"))
        assertEquals(listOf("QQ", "号码", "https://example.test/", "icon"), parseQuads("QQ|号码|https://example.test/|icon").single())
        assertEquals(listOf("名称", "", "", ""), parseQuads("名称").single())
    }
}
