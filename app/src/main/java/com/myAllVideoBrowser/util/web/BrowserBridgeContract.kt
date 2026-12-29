package com.myAllVideoBrowser.util.web

import org.json.JSONObject

/** One vocabulary for document-start scripts, late injection and legacy callbacks. */
internal object BrowserBridgeContract {
    const val VERSION = 1
    const val BRIDGE = "SurfSaveBrowserBridge"
    const val MEDIA_ALIAS = "SuperXMediaProbe"
    const val TRANSLATION_ALIAS = "SuperXTranslationBridge"
    const val PANEL_ALIAS = "SurfSaveFilterPanel"
    const val CONTENT_BLOCK = "SurfSaveContentBlockBridge"

    const val MEDIA = "media"
    const val TRANSLATION = "translation"
    const val PANEL = "panel"
    const val MAX_MEDIA = 8_192
    const val MAX_METADATA = 16_384
    const val MAX_KVS = 32_768
    const val MAX_PAGE_URL = 4_096
    const val MAX_DYNAMIC_NAMES_JSON = 64 * 1024

    sealed interface Event {
        class Media(val payload: String) : Event
        data object Translation : Event
        data class Panel(val open: Boolean) : Event
    }

    fun event(version: Int, type: String?, payload: String?): Event? {
        if (version != VERSION || type == null || type.length > 16 || payload == null) return null
        return when (type) {
            MEDIA -> payload.takeIf { it.length in 1..MAX_MEDIA && it.isNotBlank() }?.let(Event::Media)
            TRANSLATION -> Event.Translation.takeIf { payload.isEmpty() }
            PANEL -> payload.toBooleanStrictOrNull()?.let(Event::Panel)
            else -> null
        }
    }

    /** WebView returns string results with one layer of JSON quoting. */
    fun decode(value: String?, limit: Int): String {
        if (value == null || value.length > limit * 6L + 2 || value.isBlank() || value == "null") return ""
        val text = try {
            JSONObject("{\"value\":$value}").optString("value", "")
        } catch (_: org.json.JSONException) {
            value.trim('"').replace("\\/", "/")
        }
        return text.takeIf { it.length <= limit }.orEmpty()
    }
}
