package com.myAllVideoBrowser.util

import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity

/**
 * Resolves the three independent playback addresses and keeps the manifest-entry header
 * group separate from the final-media header group.
 *
 * - `sourcePageUrl` is the web page used as Origin/Referer input; SuperX never falls back
 *   to the media URL as a page.
 * - `manifestEntryUrl` is the authenticated entry used to parse the manifest.
 * - `mediaHeaders` is scoped to [mediaUrl]; `manifestEntryHeaders` is scoped to
 *   `manifestEntryUrl` (a cookie for the final media host never leaks into the entry
 *   request when the two hosts differ).
 */
internal object PlaybackRequestContextPolicy {
    data class HeaderGroups(
        val sourcePageUrl: String,
        val manifestEntryUrl: String,
        val manifestEntryHeaders: Map<String, String>,
        val mediaHeaders: Map<String, String>
    )

    fun resolveHeaderGroups(
        format: VideoFormatEntity,
        originalUrl: String,
        detectedBySuperX: Boolean,
        mediaUrl: String,
        freshCookie: (String) -> String?,
        forceEmpty: Boolean = false
    ): HeaderGroups {
        val formatPageUrl = format.sourcePageUrl?.takeIf {
            MediaRequestHeaderPolicy.originOf(it) != null
        }
        val sourcePageUrl = formatPageUrl ?: if (detectedBySuperX) {
            ""
        } else {
            originalUrl.takeIf { MediaRequestHeaderPolicy.originOf(it) != null }.orEmpty()
        }
        val manifestEntryUrl = format.manifestRequestUrl?.takeIf { it.isNotBlank() }
            ?: format.manifestUrl?.takeIf { it.isNotBlank() }
            ?: mediaUrl
        if (forceEmpty) {
            return HeaderGroups(
                sourcePageUrl = sourcePageUrl,
                manifestEntryUrl = manifestEntryUrl,
                manifestEntryHeaders = emptyMap(),
                mediaHeaders = emptyMap()
            )
        }
        val entryBaseHeaders = format.manifestRequestHeaders
            ?: MediaRequestHeaderPolicy.forTarget(
                format.httpHeaders.orEmpty(),
                mediaUrl,
                manifestEntryUrl
            )
        val manifestEntryHeaders = MediaRequestHeaderPolicy.forPlayback(
            entryBaseHeaders,
            freshCookie(manifestEntryUrl),
            formatPageUrl,
            manifestEntryUrl
        )
        val mediaHeaders = MediaRequestHeaderPolicy.forPlayback(
            format.httpHeaders.orEmpty(),
            freshCookie(mediaUrl),
            formatPageUrl,
            mediaUrl
        )
        return HeaderGroups(
            sourcePageUrl = sourcePageUrl,
            manifestEntryUrl = manifestEntryUrl,
            manifestEntryHeaders = manifestEntryHeaders,
            mediaHeaders = mediaHeaders
        )
    }
}
