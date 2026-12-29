package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import okhttp3.Headers.Companion.toHeaders
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionRequestContextPolicyTest {

    private fun request(url: String, headers: Map<String, String>): Request =
        Request.Builder().url(url).headers(headers.toHeaders()).build()

    @Test
    fun `later request with origin upgrades the in-flight context for the same url`() {
        val active = request(
            "https://cdn.hdcdn.store/1798520348/token/hls/1268900/index.m3u8",
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to "https://hsex.men/video-1268900.htm",
                "Cookie" to "session=1"
            )
        )
        val incoming = request(
            "https://cdn.hdcdn.store/1798520348/token/hls/1268900/index.m3u8",
            mapOf(
                "User-Agent" to "WebView",
                "Origin" to "https://hsex.men"
            )
        )

        val merged = DetectionRequestContextPolicy.mergeVerifyContext(
            active = active,
            incoming = incoming,
            activeIsM3u8 = false,
            incomingIsM3u8 = true,
            activeIsMpd = false,
            incomingIsMpd = false
        )

        val result = requireNotNull(merged)
        assertEquals("https://hsex.men", result.request.headers["Origin"])
        // 先到请求里有效的上下文保留，不被只带 Origin 的后到请求覆盖丢失。
        assertEquals("https://hsex.men/video-1268900.htm", result.request.headers["Referer"])
        assertEquals("session=1", result.request.headers["Cookie"])
        // 同名头以后到请求为准。
        assertEquals("WebView", result.request.headers["User-Agent"])
        assertTrue(result.isM3u8)
    }

    @Test
    fun `equivalent duplicate does not schedule another verification`() {
        val url = "https://cdn.hdcdn.store/hls/1268900/index.m3u8"
        val headers = mapOf(
            "User-Agent" to "SurfSave",
            "Referer" to "https://hsex.men/video-1268900.htm",
            "Origin" to "https://hsex.men"
        )

        val result = DetectionRequestContextPolicy.mergeVerifyContext(
            active = request(url, headers),
            incoming = request(url, headers),
            activeIsM3u8 = true,
            incomingIsM3u8 = true,
            activeIsMpd = false,
            incomingIsMpd = false
        )

        assertNull(result)
    }

    @Test
    fun `different media urls never merge request contexts`() {
        val active = request(
            "https://cdn.hdcdn.store/hls/1268900/index.m3u8",
            mapOf("Referer" to "https://hsex.men/video-1268900.htm")
        )
        val incoming = request(
            "https://c.hdcdn.store/hls/1268900/index.m3u8",
            mapOf(
                "Referer" to "https://hsex.men/video-1268900.htm",
                "Origin" to "https://hsex.men"
            )
        )

        val result = DetectionRequestContextPolicy.mergeVerifyContext(
            active = active,
            incoming = incoming,
            activeIsM3u8 = true,
            incomingIsM3u8 = true,
            activeIsMpd = false,
            incomingIsMpd = false
        )

        assertNull(result)
    }

    @Test
    fun `adding only an unrelated header does not trigger a verification upgrade`() {
        val url = "https://cdn.hdcdn.store/hls/1268900/index.m3u8"
        val active = request(
            url,
            mapOf(
                "Referer" to "https://hsex.men/video-1268900.htm",
                "Origin" to "https://hsex.men"
            )
        )
        val incoming = request(
            url,
            mapOf(
                "Referer" to "https://hsex.men/video-1268900.htm",
                "Origin" to "https://hsex.men",
                "X-Requested-With" to "XMLHttpRequest"
            )
        )

        val result = DetectionRequestContextPolicy.mergeVerifyContext(
            active = active,
            incoming = incoming,
            activeIsM3u8 = true,
            incomingIsM3u8 = true,
            activeIsMpd = false,
            incomingIsMpd = false
        )

        assertNull(result)
    }

    @Test
    fun `same format identity adopts newer context from the same source page`() {
        val existing = videoFormat(
            sourcePageUrl = "https://hsex.men/video-1268900.htm",
            headers = mapOf(
                "Referer" to "https://hsex.men/video-1268900.htm",
                "User-Agent" to "SurfSave"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = "https://hsex.men/video-1268900.htm",
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to "https://hsex.men/video-1268900.htm",
                "User-Agent" to "SurfSave"
            )
        )

        val chosen = DetectionRequestContextPolicy.chooseFormatContext(existing, incoming)

        assertSame(incoming, chosen)
        assertEquals("https://hsex.men", chosen.httpHeaders?.get("Origin"))
    }

    @Test
    fun `format context from another source page is never merged`() {
        val existing = videoFormat(
            sourcePageUrl = "https://hsex.men/video-1268900.htm",
            headers = mapOf(
                "Referer" to "https://hsex.men/video-1268900.htm",
                "User-Agent" to "SurfSave"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = "https://other.example/video-1.htm",
            headers = mapOf(
                "Origin" to "https://other.example",
                "Cookie" to "other=secret",
                "Referer" to "https://other.example/video-1.htm",
                "User-Agent" to "SurfSave"
            )
        )

        val chosen = DetectionRequestContextPolicy.chooseFormatContext(existing, incoming)

        assertSame(existing, chosen)
        assertFalse(chosen.httpHeaders.orEmpty().keys.any { it.equals("Origin", true) })
    }

    @Test
    fun `newer format with fewer context headers does not replace existing headers`() {
        val existing = videoFormat(
            sourcePageUrl = "https://hsex.men/video-1268900.htm",
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to "https://hsex.men/video-1268900.htm",
                "User-Agent" to "SurfSave"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = "https://hsex.men/video-1268900.htm",
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to "https://hsex.men/video-1268900.htm"
            )
        )

        val chosen = DetectionRequestContextPolicy.chooseFormatContext(existing, incoming)

        assertSame(existing, chosen)
        assertEquals("SurfSave", chosen.httpHeaders?.get("User-Agent"))
    }

    @Test
    fun `missing source page url is backfilled without swapping header group`() {
        val existing = videoFormat(
            sourcePageUrl = null,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to "https://hsex.men/video-1268900.htm",
                "User-Agent" to "SurfSave"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = "https://hsex.men/video-1268900.htm",
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to "https://hsex.men/video-1268900.htm",
                "User-Agent" to "SurfSave"
            )
        )

        val chosen = DetectionRequestContextPolicy.chooseFormatContext(existing, incoming)

        assertEquals("https://hsex.men/video-1268900.htm", chosen.sourcePageUrl)
        assertEquals(existing.httpHeaders, chosen.httpHeaders)
    }

    private fun videoFormat(
        sourcePageUrl: String?,
        headers: Map<String, String>
    ) = VideoFormatEntity(
        formatId = "hls-media",
        manifestUrl = "https://cdn.hdcdn.store/1798520348/token/hls/1268900/index.m3u8",
        url = "https://cdn.hdcdn.store/1798520348/token/hls/1268900/index.m3u8",
        httpHeaders = headers,
        sourcePageUrl = sourcePageUrl
    )
}
