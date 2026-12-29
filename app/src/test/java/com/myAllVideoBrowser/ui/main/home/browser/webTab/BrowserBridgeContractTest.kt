package com.myAllVideoBrowser.ui.main.home.browser.webTab

import android.app.Application
import android.webkit.JavascriptInterface
import com.myAllVideoBrowser.util.media.ContentType
import com.myAllVideoBrowser.util.web.BrowserBridgeContract as Contract
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BrowserBridgeContractTest {
    private val page = "https://page.example/view"
    private val resource = "https://media.example/file.mp4"

    @Test fun onlyKnownProtocolAndBoundedEventsAreAccepted() {
        assertNull(Contract.event(0, Contract.TRANSLATION, ""))
        assertNull(Contract.event(Contract.VERSION, "arbitrary", ""))
        assertNull(Contract.event(Contract.VERSION, Contract.PANEL, "1"))
        assertNull(Contract.event(Contract.VERSION, Contract.MEDIA, "a".repeat(Contract.MAX_MEDIA + 1)))
        assertNotNull(Contract.event(Contract.VERSION, Contract.MEDIA, "a".repeat(Contract.MAX_MEDIA)))
        assertNull(Contract.event(Contract.VERSION, Contract.TRANSLATION, "unexpected"))
        assertEquals(Contract.Event.Panel(false), Contract.event(Contract.VERSION, Contract.PANEL, "false"))
    }

    @Test fun legacyEventsUseTheSameDeliveryAndArePinnedBeforeQueueing() {
        val queued = mutableListOf<BrowserBridgeController.Delivery>()
        val first = BrowserBridgeController.Receiver(1, 1, queued::add)
        first.onMediaEvent("{}")
        first.onContentChanged()
        first.onPanel(true)
        assertEquals(3, queued.size)
        assertTrue(queued.first().event is Contract.Event.Media)
        assertSame(Contract.Event.Translation, queued[1].event)
        assertEquals(Contract.Event.Panel(true), queued[2].event)
        assertTrue(first.accepts(queued.first(), 1))
        first.generation = 2
        assertFalse(first.accepts(queued.first(), 2))
        first.postMessage(Contract.VERSION, Contract.MEDIA, "{}")
        first.close()
        first.onContentChanged()
        assertEquals(4, queued.size)
        assertFalse(first.accepts(queued.last(), 2))
        val second = BrowserBridgeController.Receiver(2, 2, queued::add)
        assertFalse(second.accepts(queued.last(), 2))
    }

    @Test fun bridgeSurfaceDoesNotExposeNativeLifecycleMethods() {
        assertEquals(setOf("postMessage", "onMediaEvent", "onContentChanged"),
            BrowserBridgeController.Receiver::class.java.declaredMethods
                .filter { it.isAnnotationPresent(JavascriptInterface::class.java) }.map { it.name }.toSet())
        for (type in listOf(BrowserBridgeController::class.java, MediaProbeController::class.java,
            PageTranslationController::class.java)) {
            assertTrue(type.declaredFields.none {
                android.app.Activity::class.java.isAssignableFrom(it.type) ||
                    androidx.fragment.app.Fragment::class.java.isAssignableFrom(it.type) ||
                    androidx.viewbinding.ViewBinding::class.java.isAssignableFrom(it.type)
            })
        }
    }

    @Test fun mediaProbesValidateMethodProtocolOriginAndThrottlePerDocument() {
        val controller = MediaProbeController()
        val json = JSONObject().put("url", resource).put("pageUrl", "https://bad.example/")
            .put("contentType", "video/mp4").put("kind", "media")
        val event = requireNotNull(controller.parse(json.toString(), 1, page, 5000))
        assertEquals(page, event.pageUrl)
        assertEquals(ContentType.VIDEO, event.mediaType)
        assertNull(controller.parse(json.toString(), 1, page, 5001))
        json.put("pageUrl", "$page/frame")
        assertEquals("$page/frame", controller.parse(json.toString(), 2, page, 5002)?.pageUrl)
        assertNull(controller.parse(json.put("method", "POST").toString(), 3, page, 5003))
        assertNull(controller.parse(json.put("method", "GET").put("url", "file:///private").toString(), 4, page, 5004))
        assertNull(controller.parse("{", 5, page, 5005))
    }

    @Test fun callbackDecodingCountsDecodedCharactersAndRejectsOversizeWireInput() {
        val json = """{"name":"中文"}"""
        assertEquals(json, Contract.decode(JSONObject.quote(json), json.length))
        assertEquals("", Contract.decode(JSONObject.quote(json), json.length - 1))
        assertEquals("", Contract.decode("a".repeat(1000), 20))
        assertEquals("", Contract.decode("null", 100))
    }

    @Test fun scriptContractsKeepCompatibilityAndUseTheCurrentProtocol() {
        for (script in listOf(BrowserPageScripts.MEDIA_PROBE_SCRIPT, BrowserPageScripts.IMAGE_SCAN_SCRIPT,
            BrowserPageScripts.INSTALL_TRANSLATION_OBSERVER_SCRIPT)) {
            assertTrue(script.contains(Contract.BRIDGE))
            assertTrue(script.contains("postMessage(${Contract.VERSION},"))
        }
        assertTrue(BrowserPageScripts.MEDIA_PROBE_SCRIPT.contains(Contract.MEDIA_ALIAS))
        assertTrue(BrowserPageScripts.INSTALL_TRANSLATION_OBSERVER_SCRIPT.contains(Contract.TRANSLATION_ALIAS))
    }
}
