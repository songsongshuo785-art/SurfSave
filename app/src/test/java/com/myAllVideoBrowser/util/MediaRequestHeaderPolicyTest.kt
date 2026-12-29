package com.myAllVideoBrowser.util

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MediaRequestHeaderPolicyTest {
    @Test
    fun `target policy strips credentials across origin but keeps safe headers`() {
        val result = MediaRequestHeaderPolicy.forTarget(
            storedHeaders = mapOf(
                "Cookie" to "session=secret",
                "Authorization" to "Bearer secret",
                "User-Agent" to "SurfSave",
                "Referer" to "https://example.com/watch"
            ),
            credentialOriginUrl = "https://media.example.com/master.m3u8",
            targetUrl = "https://cdn.example.net/segment.ts"
        )

        assertFalse(result.keys.any { it.equals("Cookie", true) })
        assertFalse(result.keys.any { it.equals("Authorization", true) })
        assertEquals("SurfSave", result["User-Agent"])
        assertEquals("https://example.com/watch", result["Referer"])
    }

    @Test
    fun `target policy keeps credentials for same origin`() {
        val result = MediaRequestHeaderPolicy.forTarget(
            storedHeaders = mapOf("Cookie" to "session=secret"),
            credentialOriginUrl = "https://media.example.com/master.m3u8",
            targetUrl = "https://media.example.com/key.bin"
        )

        assertEquals("session=secret", result["Cookie"])
    }
    @Test
    fun crossOriginFormat_dropsInheritedCredentialsButKeepsFormatCredentials() {
        val result = MediaRequestHeaderPolicy.mergeForFormat(
            sourceHeaders = mapOf(
                "Cookie" to "page=secret",
                "Authorization" to "Bearer page",
                "Referer" to "https://page.example/watch",
                "User-Agent" to "SurfSave"
            ),
            formatHeaders = mapOf(
                "Cookie" to "cdn=allowed",
                "Authorization" to "Bearer media"
            ),
            sourceUrl = "https://page.example/watch",
            mediaUrl = "https://cdn.example/stream.m3u8"
        )

        assertEquals("cdn=allowed", result["Cookie"])
        assertEquals("Bearer media", result["Authorization"])
        assertEquals("https://page.example/watch", result["Referer"])
        assertEquals("SurfSave", result["User-Agent"])
    }

    @Test
    fun originOf_normalizesDefaultPortsAndRejectsNonHttpUrls() {
        assertEquals(
            "https://hsex.men",
            MediaRequestHeaderPolicy.originOf("https://hsex.men/video-1268900.htm?from=list#top")
        )
        assertEquals(
            "http://example.com",
            MediaRequestHeaderPolicy.originOf("http://example.com:80/watch")
        )
        assertEquals(
            "https://example.com:8443",
            MediaRequestHeaderPolicy.originOf("https://example.com:8443/watch")
        )
        assertNull(MediaRequestHeaderPolicy.originOf("blob:https://hsex.men/abc"))
        assertNull(MediaRequestHeaderPolicy.originOf("/relative/path"))
        assertNull(MediaRequestHeaderPolicy.originOf(""))
        assertNull(MediaRequestHeaderPolicy.originOf(null))
    }

    @Test
    fun ensureOriginHeader_addsPageOriginOnlyForCrossOriginHttpMedia() {
        val cross = MediaRequestHeaderPolicy.ensureOriginHeader(
            headers = mapOf("Referer" to "https://hsex.men/video-1268900.htm"),
            pageUrl = "https://hsex.men/video-1268900.htm",
            mediaUrl = "https://cdn.hdcdn.store/1798520348/token/hls/1268900/index.m3u8"
        )
        assertEquals("https://hsex.men", cross["Origin"])
        assertEquals("https://hsex.men/video-1268900.htm", cross["Referer"])

        val kept = MediaRequestHeaderPolicy.ensureOriginHeader(
            headers = mapOf("Origin" to "https://existing.example"),
            pageUrl = "https://hsex.men/video-1268900.htm",
            mediaUrl = "https://cdn.hdcdn.store/index0.ts"
        )
        assertEquals("https://existing.example", kept["Origin"])

        val sameOrigin = MediaRequestHeaderPolicy.ensureOriginHeader(
            headers = emptyMap(),
            pageUrl = "https://hsex.men/video-1268900.htm",
            mediaUrl = "https://hsex.men/stream.m3u8"
        )
        assertFalse(sameOrigin.keys.any { it.equals("Origin", ignoreCase = true) })

        val invalidPage = MediaRequestHeaderPolicy.ensureOriginHeader(
            headers = emptyMap(),
            pageUrl = "blob:https://hsex.men/abc",
            mediaUrl = "https://cdn.hdcdn.store/index0.ts"
        )
        assertFalse(invalidPage.keys.any { it.equals("Origin", ignoreCase = true) })
    }

    @Test
    fun playbackHeaders_deriveOriginFromSourcePageOrStoredReferer() {
        val fromSourcePage = MediaRequestHeaderPolicy.forPlayback(
            storedHeaders = mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to "https://hsex.men/video-1268900.htm"
            ),
            freshCookie = "fresh=2",
            sourcePageUrl = "https://hsex.men/video-1268900.htm",
            mediaUrl = "https://c.hdcdn.store/1798520348/token/hls/1268900/index.m3u8"
        )
        assertEquals("https://hsex.men", fromSourcePage["Origin"])
        assertEquals("fresh=2", fromSourcePage["Cookie"])

        val fromReferer = MediaRequestHeaderPolicy.forPlayback(
            storedHeaders = mapOf("Referer" to "https://page.example/watch/1"),
            freshCookie = null,
            sourcePageUrl = null,
            mediaUrl = "https://cdn.example/master.m3u8"
        )
        assertEquals("https://page.example", fromReferer["Origin"])

        val sameOrigin = MediaRequestHeaderPolicy.forPlayback(
            storedHeaders = mapOf("Referer" to "https://page.example/watch/1"),
            freshCookie = null,
            sourcePageUrl = "https://page.example/watch/1",
            mediaUrl = "https://page.example/stream.m3u8"
        )
        assertFalse(sameOrigin.keys.any { it.equals("Origin", ignoreCase = true) })
    }

    @Test
    fun targetPolicy_synthesizesOriginFromRefererAcrossCdnHopsWithoutLeakingCredentials() {
        val result = MediaRequestHeaderPolicy.forTarget(
            storedHeaders = mapOf(
                "Referer" to "https://hsex.men/video-1268900.htm",
                "Cookie" to "session=origin",
                "Authorization" to "Bearer origin",
                "User-Agent" to "SurfSave"
            ),
            credentialOriginUrl = "https://origin.example/master.m3u8",
            targetUrl = "https://cdn.hdcdn.store/hls/1268900/index0.ts"
        )

        assertEquals("https://hsex.men", result["Origin"])
        assertEquals("https://hsex.men/video-1268900.htm", result["Referer"])
        assertEquals("SurfSave", result["User-Agent"])
        assertFalse(result.keys.any { it.equals("Cookie", ignoreCase = true) })
        assertFalse(result.keys.any { it.equals("Authorization", ignoreCase = true) })
    }

    @Test
    fun crossOriginFormatMerge_addsOriginFromSourcePage() {
        val result = MediaRequestHeaderPolicy.mergeForFormat(
            sourceHeaders = mapOf(
                "Referer" to "https://hsex.men/video-1268900.htm",
                "User-Agent" to "SurfSave"
            ),
            formatHeaders = emptyMap(),
            sourceUrl = "https://hsex.men/video-1268900.htm",
            mediaUrl = "https://cdn.hdcdn.store/hls/1268900/index.m3u8"
        )
        assertTrue(result.keys.any { it.equals("Origin", ignoreCase = true) })
        assertEquals("https://hsex.men", result["Origin"])
    }

    @Test
    fun playbackHeaders_replaceCookieAndRemoveUnsafeHeaders() {
        val parsed = MediaRequestHeaderPolicy.fromJsonObject(
            JSONObject(
                mapOf(
                    "Cookie" to "old=1",
                    "Host" to "wrong.example",
                    "User-Agent" to "SurfSave"
                )
            )
        )
        val result = MediaRequestHeaderPolicy.forPlayback(parsed, "fresh=2")

        assertEquals("fresh=2", result["Cookie"])
        assertEquals("SurfSave", result["User-Agent"])
        assertFalse(result.keys.any { it.equals("Host", ignoreCase = true) })
    }
}
