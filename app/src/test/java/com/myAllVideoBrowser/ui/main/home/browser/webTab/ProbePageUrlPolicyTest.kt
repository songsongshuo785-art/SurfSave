package com.myAllVideoBrowser.ui.main.home.browser.webTab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProbePageUrlPolicyTest {
    @Test
    fun sameOriginEventUrl_isAcceptedOverNativeUrl() {
        assertEquals(
            "https://hsex.men/video-1268900.htm?frame=1",
            ProbePageUrlPolicy.resolve(
                eventPageUrl = "https://hsex.men/video-1268900.htm?frame=1",
                nativePageUrl = "https://hsex.men/video-1268900.htm"
            )
        )
    }

    @Test
    fun crossOriginEventUrl_fallsBackToNativeUrl() {
        assertEquals(
            "https://hsex.men/video-1268900.htm",
            ProbePageUrlPolicy.resolve(
                eventPageUrl = "https://evil.example/fake-page",
                nativePageUrl = "https://hsex.men/video-1268900.htm"
            )
        )
    }

    @Test
    fun malformedOrBlankEventUrl_usesNativeUrl() {
        assertEquals(
            "https://hsex.men/video-1268900.htm",
            ProbePageUrlPolicy.resolve(
                eventPageUrl = "about:blank",
                nativePageUrl = "https://hsex.men/video-1268900.htm"
            )
        )
        assertEquals(
            "https://hsex.men/video-1268900.htm",
            ProbePageUrlPolicy.resolve(
                eventPageUrl = "",
                nativePageUrl = "https://hsex.men/video-1268900.htm"
            )
        )
    }

    @Test
    fun missingNativePageUrl_neverTrustsScriptReportedUrl() {
        assertNull(ProbePageUrlPolicy.resolve("https://hsex.men/video-1", null))
        assertNull(ProbePageUrlPolicy.resolve("https://hsex.men/video-1", "about:blank"))
        assertNull(ProbePageUrlPolicy.resolve("https://hsex.men/video-1", ""))
    }
}
