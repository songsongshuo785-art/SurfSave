package com.myAllVideoBrowser.ui.main.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackRefreshSourceResolverTest {
    private val pageUrl = "https://hsex.men/video-1268900.htm"
    private val entryUrl = "https://origin.hdcdn.store/auth/hls/1268900/index.m3u8"
    private val mediaUrl = "https://cdn.hdcdn.store/token/hls/1268900/index.m3u8"

    @Test
    fun superXRefresh_usesManifestEntryUrlNotSourcePage() {
        val plan = PlaybackRefreshPlanResolver.resolve(true, PlaybackMediaKind.HLS)

        assertEquals(
            entryUrl,
            PlaybackRefreshSourceResolver.resolve(plan, pageUrl, entryUrl, mediaUrl)
        )
    }

    @Test
    fun superXRefresh_fallsBackToMediaUrlWhenManifestEntryMissing() {
        val plan = PlaybackRefreshPlanResolver.resolve(true, PlaybackMediaKind.HLS)

        assertEquals(
            mediaUrl,
            PlaybackRefreshSourceResolver.resolve(plan, pageUrl, "", mediaUrl)
        )
    }

    @Test
    fun nonSuperXRefresh_keepsSourcePageFlow() {
        val plan = PlaybackRefreshPlanResolver.resolve(false, PlaybackMediaKind.HLS)

        assertEquals(
            pageUrl,
            PlaybackRefreshSourceResolver.resolve(plan, pageUrl, entryUrl, mediaUrl)
        )
    }

    @Test
    fun nonSuperXRefresh_neverFallsBackToMediaUrlAsPage() {
        val plan = PlaybackRefreshPlanResolver.resolve(false, PlaybackMediaKind.HLS)

        assertNull(PlaybackRefreshSourceResolver.resolve(plan, "", entryUrl, mediaUrl))
        assertNull(
            PlaybackRefreshSourceResolver.resolve(plan, "about:blank", entryUrl, mediaUrl)
        )
    }

    @Test
    fun invalidResolvedTargetReturnsNull() {
        val plan = PlaybackRefreshPlanResolver.resolve(true, PlaybackMediaKind.HLS)

        assertNull(PlaybackRefreshSourceResolver.resolve(plan, pageUrl, "blob:abc", "nope"))
    }
}
