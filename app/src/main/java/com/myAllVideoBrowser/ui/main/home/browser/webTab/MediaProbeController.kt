package com.myAllVideoBrowser.ui.main.home.browser.webTab

import com.myAllVideoBrowser.util.media.BrowserMediaClassifier
import com.myAllVideoBrowser.util.media.ContentType
import com.myAllVideoBrowser.util.web.BrowserBridgeContract
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/** Turns untrusted JS input into a validated event. Native code supplies UA and request headers. */
internal class MediaProbeController {
    class Probe(
        val url: String, val pageUrl: String, val kind: String,
        val contentType: String, val mediaType: ContentType, val title: String
    )

    private val throttle = MediaProbeThrottle(4_000L)

    fun parse(payload: String, generation: Long, nativePageUrl: String?, now: Long): Probe? {
        if (payload.length !in 1..BrowserBridgeContract.MAX_MEDIA) return null
        val event = try {
            JSONObject(payload)
        } catch (_: JSONException) {
            return null
        }
        val method = event.optString("method", "GET").uppercase(Locale.US)
        if (method != "GET" && method != "HEAD") return null
        val url = event.optString("url", "").trim()
        if (url.toHttpUrlOrNull() == null) return null
        val kind = event.optString("kind", "")
        val contentType = event.optString("contentType", "")
        val type = BrowserMediaClassifier.classify(
            url = url,
            contentType = contentType,
            manifestHint = event.optString("manifestKind", "")
        )
        if (type == ContentType.OTHER) return null
        val image = type == ContentType.IMAGE && kind == "image-scan"
        if (!image && !throttle.accept(generation, url, contentType, now)) return null
        val page = ProbePageUrlPolicy.resolve(event.optString("pageUrl", ""), nativePageUrl)
        return Probe(url, page.orEmpty(), kind, contentType, type, event.optString("title", ""))
    }
}
