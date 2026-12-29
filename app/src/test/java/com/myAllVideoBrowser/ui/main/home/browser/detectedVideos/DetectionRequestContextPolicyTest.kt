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

    private val mediaUrl = "https://cdn.hdcdn.store/1798520348/token/hls/1268900/index.m3u8"
    private val pageUrl = "https://hsex.men/video-1268900.htm"

    private fun request(url: String, headers: Map<String, String>): Request =
        Request.Builder().url(url).headers(headers.toHeaders()).build()

    @Test
    fun `new context fully containing old context upgrades with whole incoming request`() {
        val active = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl,
                "Cookie" to "session=1"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "WebView",
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "Cookie" to "session=1"
            )
        )

        val result = requireNotNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = false,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )

        // Whole request group is adopted (no header splicing): incoming UA wins.
        assertSame(incoming, result.request)
        assertEquals("https://hsex.men", result.request.headers["Origin"])
        assertEquals(pageUrl, result.request.headers["Referer"])
        assertEquals("session=1", result.request.headers["Cookie"])
        assertEquals("WebView", result.request.headers["User-Agent"])
        assertTrue(result.isM3u8)
    }

    @Test
    fun `new context missing old authentication is not adopted even when it adds origin`() {
        val active = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl,
                "Cookie" to "session=1"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "WebView",
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl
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
    fun `incomparable key fields need actual segment verification before replacing auth context`() {
        val active = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl,
                "Cookie" to "session=1"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "SurfSave",
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl
            )
        )

        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )

        val verified = requireNotNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false,
                incomingSegmentVerified = true
            )
        )
        assertSame(incoming, verified.request)
        assertNull(verified.request.headers["Cookie"])
    }

    @Test
    fun `superset with changed credentials is never spliced and needs verification`() {
        val active = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl,
                "Cookie" to "session=old"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "SurfSave",
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "Cookie" to "session=new"
            )
        )

        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )

        val verified = requireNotNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false,
                incomingSegmentVerified = true
            )
        )
        assertEquals("session=new", verified.request.headers["Cookie"])
        assertFalse(verified.request.headers.values("Cookie").any { it.contains("old") })
    }

    @Test
    fun `more headers but losing a key field is rejected`() {
        val active = request(
            mediaUrl,
            mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "Cookie" to "session=1",
                "User-Agent" to "SurfSave"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "X-Extra" to "1",
                "X-Extra-2" to "2"
            )
        )

        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )
    }

    @Test
    fun `source conflicts are rejected even when the incoming context is verified`() {
        val active = request(
            mediaUrl,
            mapOf(
                "Referer" to pageUrl,
                "Cookie" to "session=1"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "Origin" to "https://other.example",
                "Referer" to "https://other.example/video",
                "Cookie" to "session=2"
            )
        )

        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false,
                incomingSegmentVerified = true
            )
        )
    }

    @Test
    fun `equivalent duplicate does not schedule another verification`() {
        val headers = mapOf(
            "User-Agent" to "SurfSave",
            "Referer" to pageUrl,
            "Origin" to "https://hsex.men"
        )
        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = request(mediaUrl, headers),
                incoming = request(mediaUrl, headers),
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )
    }

    @Test
    fun `different media urls never merge request contexts`() {
        val active = request(
            mediaUrl,
            mapOf("Referer" to pageUrl, "Origin" to "https://hsex.men")
        )
        val incoming = request(
            "https://c.hdcdn.store/1798520348/token/hls/1268900/index.m3u8",
            mapOf(
                "Referer" to pageUrl,
                "Origin" to "https://hsex.men",
                "Cookie" to "session=1"
            )
        )

        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )
    }

    @Test
    fun `same format identity adopts newer superset context from the same source page`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )

        val chosen = DetectionRequestContextPolicy.chooseFormatContext(existing, incoming)

        assertSame(incoming, chosen)
        assertEquals("https://hsex.men", chosen.httpHeaders?.get("Origin"))
    }

    @Test
    fun `format with origin but missing old cookie keeps existing unless segment verified`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave"
            )
        )

        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
        assertSame(
            incoming,
            DetectionRequestContextPolicy.chooseFormatContext(
                existing,
                incoming,
                newContextSegmentVerified = true
            )
        )
    }

    @Test
    fun `format with changed credentials keeps existing unless segment verified`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=old"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=new",
                "Authorization" to "Bearer new"
            )
        )

        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
        assertSame(
            incoming,
            DetectionRequestContextPolicy.chooseFormatContext(
                existing,
                incoming,
                newContextSegmentVerified = true
            )
        )
    }

    @Test
    fun `format context from another source page is never merged even when verified`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Referer" to pageUrl,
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

        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
        assertSame(
            existing,
            DetectionRequestContextPolicy.chooseFormatContext(
                existing,
                incoming,
                newContextSegmentVerified = true
            )
        )
        assertFalse(existing.httpHeaders.orEmpty().keys.any { it.equals("Origin", true) })
    }

    @Test
    fun `format with more headers but losing a key field keeps existing`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "X-Extra" to "1"
            )
        )

        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
    }

    @Test
    fun `missing source page url is backfilled without swapping header group`() {
        val headers = mapOf(
            "Origin" to "https://hsex.men",
            "Referer" to pageUrl,
            "User-Agent" to "SurfSave"
        )
        val existing = videoFormat(sourcePageUrl = null, headers = headers)
        val incoming = videoFormat(sourcePageUrl = pageUrl, headers = headers)

        val chosen = DetectionRequestContextPolicy.chooseFormatContext(existing, incoming)

        assertEquals(pageUrl, chosen.sourcePageUrl)
        assertEquals(existing.httpHeaders, chosen.httpHeaders)
    }

    @Test
    fun `single request origin and referer conflict is rejected even when verified`() {
        val active = request(
            mediaUrl,
            mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to "https://other.example/video",
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1",
                "X-Extra" to "1"
            )
        )

        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )
        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false,
                incomingSegmentVerified = true
            )
        )
    }

    @Test
    fun `malformed origin header is rejected as invalid source`() {
        val active = request(
            mediaUrl,
            mapOf(
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "Origin" to "null",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )

        assertNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )
    }

    @Test
    fun `missing source on one side is unknown not conflict`() {
        val active = request(
            mediaUrl,
            mapOf(
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )
        val incoming = request(
            mediaUrl,
            mapOf(
                "Origin" to "https://hsex.men",
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )

        val result = requireNotNull(
            DetectionRequestContextPolicy.mergeVerifyContext(
                active = active,
                incoming = incoming,
                activeIsM3u8 = true,
                incomingIsM3u8 = true,
                activeIsMpd = false,
                incomingIsMpd = false
            )
        )
        assertSame(incoming, result.request)
    }

    @Test
    fun `format entry group losing cookie while media group gains origin is rejected`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Cookie" to "session=1",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave"
            ),
            manifestHeaders = mapOf(
                "Cookie" to "session=1",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Cookie" to "session=1",
                "Origin" to "https://hsex.men",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave"
            ),
            manifestHeaders = mapOf(
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave"
            )
        )

        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
        assertSame(
            incoming,
            DetectionRequestContextPolicy.chooseFormatContext(
                existing,
                incoming,
                newContextSegmentVerified = true
            )
        )
    }

    @Test
    fun `format entry group losing referer while media group adds fields is rejected`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Cookie" to "session=1",
                "User-Agent" to "SurfSave"
            ),
            manifestHeaders = mapOf(
                "Cookie" to "session=1",
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Cookie" to "session=1",
                "Referer" to pageUrl,
                "Origin" to "https://hsex.men",
                "User-Agent" to "SurfSave"
            ),
            manifestHeaders = mapOf(
                "Cookie" to "session=1",
                "User-Agent" to "SurfSave"
            )
        )

        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
    }

    @Test
    fun `explicit manifest entry headers disappearing is treated as downgrade`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Cookie" to "session=1",
                "User-Agent" to "SurfSave"
            ),
            manifestHeaders = mapOf(
                "Cookie" to "session=1",
                "User-Agent" to "SurfSave"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Cookie" to "session=1",
                "User-Agent" to "SurfSave"
            ),
            manifestHeaders = null
        )

        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
        assertSame(
            incoming,
            DetectionRequestContextPolicy.chooseFormatContext(
                existing,
                incoming,
                newContextSegmentVerified = true
            )
        )
    }

    @Test
    fun `format internal cross group source conflict is rejected even when verified`() {
        val existing = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Referer" to pageUrl,
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )
        val incoming = videoFormat(
            sourcePageUrl = pageUrl,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "Referer" to "https://other.example/video",
                "User-Agent" to "SurfSave",
                "Cookie" to "session=1"
            )
        )

        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
        assertSame(
            existing,
            DetectionRequestContextPolicy.chooseFormatContext(
                existing,
                incoming,
                newContextSegmentVerified = true
            )
        )
    }

    @Test
    fun `format with unknown source on one side is upgraded when headers grow`() {
        val existing = videoFormat(
            sourcePageUrl = null,
            headers = mapOf("User-Agent" to "SurfSave")
        )
        val incoming = videoFormat(
            sourcePageUrl = null,
            headers = mapOf(
                "Origin" to "https://hsex.men",
                "User-Agent" to "SurfSave"
            )
        )

        val chosen = DetectionRequestContextPolicy.chooseFormatContext(existing, incoming)
        assertSame(incoming, chosen)
    }

    private fun videoFormat(
        sourcePageUrl: String?,
        headers: Map<String, String>,
        manifestHeaders: Map<String, String>? = null
    ) = VideoFormatEntity(
        formatId = "hls-media",
        manifestUrl = mediaUrl,
        manifestRequestUrl = mediaUrl,
        url = mediaUrl,
        httpHeaders = headers,
        manifestRequestHeaders = manifestHeaders,
        sourcePageUrl = sourcePageUrl
    )

    @Test
    fun implicitEntryCannotLoseAuthenticationWhenExplicitHeadersAppear() {
        val common = mapOf("User-Agent" to "browser", "Cookie" to "session=1")
        val existing = videoFormat(pageUrl, common)
        val incoming = videoFormat(
            pageUrl, common + ("Referer" to pageUrl), mapOf("User-Agent" to "browser")
        )
        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, incoming))
        val emptyEntry = incoming.copy(manifestRequestHeaders = emptyMap())
        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, emptyEntry))
    }

    @Test
    fun explicitEntryCanImproveImplicitHeadersWithoutLosingExistingFields() {
        val common = mapOf("User-Agent" to "browser", "Authorization" to "Bearer example")
        val existing = videoFormat(pageUrl, common)
        val better = videoFormat(pageUrl, common, common + ("Referer" to pageUrl))
        assertSame(better, DetectionRequestContextPolicy.chooseFormatContext(existing, better))
        val same = videoFormat(pageUrl, common, common)
        assertSame(existing, DetectionRequestContextPolicy.chooseFormatContext(existing, same))
    }
}
