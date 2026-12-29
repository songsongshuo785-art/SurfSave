package com.myAllVideoBrowser.ui.main.home.browser.webTab

import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.site_adapters.FilterPanelStateBridge
import com.myAllVideoBrowser.util.site_adapters.Rule34FilterPanelProbe
import com.myAllVideoBrowser.util.web.BrowserBridgeContract as Contract
import java.lang.ref.WeakReference
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/** A new attachment identity is required even when a renderer recovers the same URL. */
internal class BrowserBridgeController {
    class Delivery(val attachment: Long, val generation: Long, val event: Contract.Event)

    private val mailbox = Channel<Delivery>(capacity = 512)
    val events = mailbox.receiveAsFlow()
    private var view = WeakReference<WebView>(null)
    private val handlers = mutableListOf<ScriptHandler>()
    private var nextId = 0L
    private val overloadLogged = java.util.concurrent.atomic.AtomicBoolean()
    private var receiver: Receiver? = null

    /** Boundaries are captured before the bridge thread yields to the UI thread. */
    class Receiver(
        private val id: Long,
        @Volatile var generation: Long,
        private val deliver: (Delivery) -> Unit
    ) {
        @Volatile private var active = true

        @JavascriptInterface
        fun postMessage(version: Int, type: String?, payload: String?) {
            val page = generation
            if (!active) return
            val event = Contract.event(version, type, payload) ?: return
            if (active) deliver(Delivery(id, page, event))
        }

        @JavascriptInterface
        fun onMediaEvent(payload: String?) = postMessage(Contract.VERSION, Contract.MEDIA, payload)

        @JavascriptInterface
        fun onContentChanged() = postMessage(Contract.VERSION, Contract.TRANSLATION, "")

        fun onPanel(open: Boolean) = postMessage(Contract.VERSION, Contract.PANEL, open.toString())

        fun accepts(item: Delivery, currentGeneration: Long) = active && id == item.attachment &&
            item.generation == generation && item.generation == currentGeneration

        fun close() { active = false }
    }

    fun attach(webView: WebView, generation: Long) {
        detach()
        view = WeakReference(webView)
        val current = Receiver(++nextId, generation) { delivery ->
            if (mailbox.trySend(delivery).isFailure && overloadLogged.compareAndSet(false, true)) {
                AppLogger.w("Browser bridge queue at capacity")
            }
        }
        receiver = current
        webView.addJavascriptInterface(current, Contract.BRIDGE)
        webView.addJavascriptInterface(current, Contract.MEDIA_ALIAS)
        webView.addJavascriptInterface(current, Contract.TRANSLATION_ALIAS)
        webView.addJavascriptInterface(FilterPanelStateBridge(current::onPanel), Contract.PANEL_ALIAS)
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        for (script in listOf(BrowserPageScripts.MEDIA_PROBE_SCRIPT, Rule34FilterPanelProbe.SCRIPT)) {
            try {
                handlers += WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))
            } catch (error: RuntimeException) {
                AppLogger.d("Document-start script unavailable: ${error.javaClass.simpleName}")
            }
        }
    }

    fun beginPage(generation: Long) {
        receiver?.generation = generation
        overloadLogged.set(false)
    }

    fun isAttached(webView: WebView, generation: Long) =
        view.get() === webView && receiver?.generation == generation

    fun accepts(delivery: Delivery, webView: WebView?, currentGeneration: Long): Boolean =
        webView != null && view.get() === webView &&
            receiver?.accepts(delivery, currentGeneration) == true

    fun injectMedia(webView: WebView?) {
        if (webView != null && view.get() === webView) {
            webView.evaluateJavascript(BrowserPageScripts.MEDIA_PROBE_SCRIPT, null)
        }
    }

    fun detach() {
        receiver?.close()
        receiver = null
        if (handlers.isNotEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            handlers.forEach { handler ->
                runCatching { handler.remove() }.onFailure {
                    AppLogger.d("Document script detach failed: ${it.javaClass.simpleName}")
                }
            }
        }
        handlers.clear()
        view.get()?.let { webView ->
            listOf(Contract.BRIDGE, Contract.MEDIA_ALIAS, Contract.TRANSLATION_ALIAS, Contract.PANEL_ALIAS)
                .forEach { name ->
                    runCatching { webView.removeJavascriptInterface(name) }.onFailure {
                        AppLogger.d("Browser bridge detach failed: ${it.javaClass.simpleName}")
                    }
                }
        }
        view.clear()
        while (mailbox.tryReceive().isSuccess) {
            // Drain deliveries that were queued for the previous WebView.
        }
    }
}
