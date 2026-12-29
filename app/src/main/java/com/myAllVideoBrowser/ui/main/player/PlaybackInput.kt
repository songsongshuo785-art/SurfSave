package com.myAllVideoBrowser.ui.main.player

import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri
import com.myAllVideoBrowser.util.AppLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Immutable input for a single selected format. Never include addresses or headers in logs. */
internal data class PlaybackInput(
    val url: Uri,
    val headers: Map<String, String> = emptyMap(),
    val kind: PlaybackMediaKind = PlaybackMediaKind.AUTO,
    val formatId: String = "",
    val height: Int = 0,
    val source: String = "",
    val pageUrl: String = "",
    val extractorInput: String? = null,
    val entryUrl: String = "",
    val entryHeaders: Map<String, String> = emptyMap(),
    val identity: String = "",
    val superX: Boolean = false,
    val extractedAt: Long = 0L,
    val live: Boolean = false
) {
    override fun toString(): String = "PlaybackInput(kind=$kind, superX=$superX, live=$live)"

    companion object {
        fun read(args: Bundle?, fallbackUrl: Uri, fallbackHeaders: Map<String, String>) =
            with(VideoPlayerFragment.Companion) {
                val url = args?.getString(VIDEO_URL)?.toUri() ?: fallbackUrl
                PlaybackInput(
                    url = url,
                    headers = args?.getString(VIDEO_HEADERS)?.let(::headers)
                        ?: if (url == fallbackUrl) fallbackHeaders.toMap() else emptyMap(),
                    kind = PlaybackMediaKind.fromSerialized(args?.getString(VIDEO_MEDIA_KIND)),
                    formatId = args?.getString(VIDEO_FORMAT_ID).orEmpty(),
                    height = args?.getInt(VIDEO_FORMAT_HEIGHT) ?: 0,
                    pageUrl = args?.getString(VIDEO_PAGE_URL).orEmpty(),
                    extractorInput = args?.getString(VIDEO_EXTRACTOR_INPUT_URL),
                    entryUrl = args?.getString(VIDEO_MANIFEST_ENTRY_URL).orEmpty(),
                    entryHeaders = headers(args?.getString(VIDEO_MANIFEST_ENTRY_HEADERS)),
                    identity = args?.getString(VIDEO_MEDIA_IDENTITY).orEmpty(),
                    source = args?.getString(VIDEO_SOURCE).orEmpty(),
                    superX = args?.getBoolean(VIDEO_DETECTED_BY_SUPER_X) == true,
                    extractedAt = args?.getLong(VIDEO_EXTRACTED_AT) ?: 0L,
                    live = args?.getBoolean(VIDEO_IS_LIVE, false) == true
                )
            }

        private fun headers(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            return try {
                Json.parseToJsonElement(raw).jsonObject.mapValues { (_, value) ->
                    value.jsonPrimitive.content
                }
            } catch (error: IllegalArgumentException) {
                AppLogger.w("Invalid playback headers: ${error.javaClass.simpleName}")
                emptyMap()
            }
        }
    }
}
