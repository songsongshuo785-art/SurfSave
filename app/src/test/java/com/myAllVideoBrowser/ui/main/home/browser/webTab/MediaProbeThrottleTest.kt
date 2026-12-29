package com.myAllVideoBrowser.ui.main.home.browser.webTab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaProbeThrottleTest {
    private val throttle = MediaProbeThrottle(4_000L)
    private val url = "https://media.example/video.m3u8"

    @Test
    fun reloadWithinIntervalAcceptsNewGenerationAndIgnoresDelayedOldEvent() {
        assertTrue(throttle.accept(1, url, "", 100))
        assertFalse(throttle.accept(1, url, "", 200))
        assertTrue(throttle.accept(2, url, "", 300))
        assertFalse(throttle.accept(1, url, "", 400))
        assertFalse(throttle.accept(2, url, "", 500))
        assertTrue(throttle.accept(2, url, "", 4_300))
    }

    @Test
    fun sameDocumentPreservesUrlAndContentTypeGrouping() {
        assertTrue(throttle.accept(3, url, "", 100))
        assertFalse(throttle.accept(3, "$url#section", "", 101))
        assertTrue(throttle.accept(3, url, "application/x-mpegurl", 102))
        assertTrue(throttle.accept(3, "$url?id=2", "", 103))
    }
}
