package com.myAllVideoBrowser.ui.main.home.browser.webTab

import java.util.Locale

/** Called on the UI thread after the bridge event's document generation has been checked. */
internal class MediaProbeThrottle(private val intervalMs: Long) {
    private val events = mutableMapOf<String, Long>()
    private var generation: Long? = null

    fun accept(pageGeneration: Long, url: String, contentType: String, now: Long): Boolean {
        val previousGeneration = generation
        if (previousGeneration != null && pageGeneration < previousGeneration) return false
        if (pageGeneration != previousGeneration) {
            events.clear()
            generation = pageGeneration
        }
        val key = buildMediaProbeThrottleKey(url, contentType)
        val previous = events[key]
        if (previous != null && now - previous < intervalMs) return false
        events[key] = now
        trimRecentMediaProbeEvents(now)
        return true
    }

    private fun buildMediaProbeThrottleKey(url: String, contentType: String): String {
        val normalizedUrl = url.substringBefore("#")
            .replace(Regex("""([?&])(utm_[^=&]+|fbclid|gclid|cache_bust|_)=([^&]*)"""), "$1")
            .trimEnd('?', '&')
            .lowercase(Locale.US)
        return "$normalizedUrl|${contentType.lowercase(Locale.US)}"
    }

    private fun trimRecentMediaProbeEvents(now: Long) {
        if (events.size <= 160) {
            return
        }

        val iterator = events.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value > 60_000L) {
                iterator.remove()
            }
        }
    }
}
