package com.myAllVideoBrowser.ui.main.home.browser.webTab

import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy

/**
 * Resolves the page URL used to build native media request headers for JS-reported
 * probe events.
 *
 * Trust model:
 * - The native page URL (committed WebView URL or the last page context URL from the
 *   navigation lifecycle) is the only trusted source. Address-bar text that has not been
 *   committed is never used.
 * - A JS-reported page URL is accepted only when it is a valid HTTP(S) URL on the same
 *   origin as the native page URL (which keeps same-origin iframe URLs precise).
 * - A cross-origin or malformed JS page URL falls back to the native page URL; when no
 *   native page URL is available the resolver returns null rather than trusting script data.
 */
internal object ProbePageUrlPolicy {
    fun resolve(eventPageUrl: String?, nativePageUrl: String?): String? {
        val native = nativePageUrl?.trim()?.takeIf {
            MediaRequestHeaderPolicy.originOf(it) != null
        } ?: return null
        val event = eventPageUrl?.trim()?.takeIf {
            MediaRequestHeaderPolicy.originOf(it) != null
        } ?: return native
        return if (MediaRequestHeaderPolicy.originOf(event) ==
            MediaRequestHeaderPolicy.originOf(native)
        ) {
            event
        } else {
            native
        }
    }
}
