package com.myAllVideoBrowser.util

import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRequestContextPolicyTest {
    private val pageUrl = "https://hsex.men/video-1268900.htm"
    private val entryUrl = "https://entry.hdcdn.test/auth/hls/1268900/index.m3u8"
    private val mediaUrl = "https://cdn.hdcdn.test/final/hls/1268900/index.m3u8"

    @Test
    fun manifestEntryAndMediaHeaders_keepIndependentCredentialScopes() {
        val format = VideoFormatEntity(
            formatId = "hls-media",
            manifestUrl = mediaUrl,
            manifestRequestUrl = entryUrl,
            url = mediaUrl,
            sourcePageUrl = pageUrl,
            httpHeaders = mapOf(
                "Cookie" to "media=stored",
                "Referer" to pageUrl,
                "User-Agent" to "UA"
            ),
            manifestRequestHeaders = mapOf(
                "Cookie" to "entry=stored",
                "Referer" to pageUrl,
                "User-Agent" to "UA"
            )
        )
        val cookies = mapOf(
            entryUrl to "entry=fresh",
            mediaUrl to "media=fresh"
        )

        val groups = PlaybackRequestContextPolicy.resolveHeaderGroups(
            format = format,
            originalUrl = mediaUrl,
            detectedBySuperX = true,
            mediaUrl = mediaUrl,
            freshCookie = { cookies[it] }
        )

        assertEquals(pageUrl, groups.sourcePageUrl)
        assertEquals(entryUrl, groups.manifestEntryUrl)
        assertEquals("entry=fresh", groups.manifestEntryHeaders["Cookie"])
        assertEquals("media=fresh", groups.mediaHeaders["Cookie"])
        assertEquals("https://hsex.men", groups.manifestEntryHeaders["Origin"])
        assertEquals("https://hsex.men", groups.mediaHeaders["Origin"])
        assertFalse(groups.manifestEntryHeaders["Cookie"]!!.contains("media"))
        assertFalse(groups.mediaHeaders["Cookie"]!!.contains("entry"))
    }

    @Test
    fun crossHostManifestEntryWithoutOwnHeaders_doesNotLeakMediaCookieIntoEntryRequest() {
        val format = VideoFormatEntity(
            formatId = "hls-media",
            manifestUrl = mediaUrl,
            manifestRequestUrl = entryUrl,
            url = mediaUrl,
            sourcePageUrl = pageUrl,
            httpHeaders = mapOf(
                "Cookie" to "media=stored",
                "Referer" to pageUrl,
                "User-Agent" to "UA"
            ),
            manifestRequestHeaders = null
        )
        val cookies = mapOf(mediaUrl to "media=fresh")

        val groups = PlaybackRequestContextPolicy.resolveHeaderGroups(
            format = format,
            originalUrl = mediaUrl,
            detectedBySuperX = true,
            mediaUrl = mediaUrl,
            freshCookie = { cookies[it] }
        )

        assertNull(groups.manifestEntryHeaders["Cookie"])
        assertEquals("media=fresh", groups.mediaHeaders["Cookie"])
        assertEquals("https://hsex.men", groups.manifestEntryHeaders["Origin"])
        assertEquals("https://hsex.men", groups.mediaHeaders["Origin"])
    }

    @Test
    fun superXWithoutSourcePage_neverUsesMediaUrlAsSourcePage() {
        val format = VideoFormatEntity(
            formatId = "hls-media",
            manifestUrl = mediaUrl,
            manifestRequestUrl = entryUrl,
            url = mediaUrl,
            sourcePageUrl = null,
            httpHeaders = mapOf("User-Agent" to "UA")
        )

        val groups = PlaybackRequestContextPolicy.resolveHeaderGroups(
            format = format,
            originalUrl = mediaUrl,
            detectedBySuperX = true,
            mediaUrl = mediaUrl,
            freshCookie = { null }
        )

        assertTrue(groups.sourcePageUrl.isEmpty())
        assertEquals(entryUrl, groups.manifestEntryUrl)
    }

    @Test
    fun nonSuperXWithoutFormatSourcePage_fallsBackToOriginalPage() {
        val format = VideoFormatEntity(
            formatId = "hls",
            manifestUrl = mediaUrl,
            url = mediaUrl,
            sourcePageUrl = null,
            httpHeaders = mapOf(
                "Referer" to pageUrl,
                "User-Agent" to "UA"
            )
        )

        val groups = PlaybackRequestContextPolicy.resolveHeaderGroups(
            format = format,
            originalUrl = pageUrl,
            detectedBySuperX = false,
            mediaUrl = mediaUrl,
            freshCookie = { null }
        )

        assertEquals(pageUrl, groups.sourcePageUrl)
        assertEquals("https://hsex.men", groups.mediaHeaders["Origin"])
    }

    @Test
    fun forceEmpty_stillResolvesAddressesButReturnsNoHeaders() {
        val format = VideoFormatEntity(
            formatId = "hls-media",
            manifestUrl = mediaUrl,
            manifestRequestUrl = entryUrl,
            url = mediaUrl,
            sourcePageUrl = pageUrl,
            httpHeaders = mapOf("Cookie" to "media=stored")
        )

        val groups = PlaybackRequestContextPolicy.resolveHeaderGroups(
            format = format,
            originalUrl = mediaUrl,
            detectedBySuperX = true,
            mediaUrl = mediaUrl,
            freshCookie = { "should-not-be-used" },
            forceEmpty = true
        )

        assertEquals(pageUrl, groups.sourcePageUrl)
        assertEquals(entryUrl, groups.manifestEntryUrl)
        assertTrue(groups.manifestEntryHeaders.isEmpty())
        assertTrue(groups.mediaHeaders.isEmpty())
    }
}
