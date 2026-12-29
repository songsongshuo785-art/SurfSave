package com.myAllVideoBrowser.ui.main.player

import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy

/**
 * Chooses which URL the built-in player may request when recovering from 401/403.
 *
 * The three addresses have distinct meanings and must not be conflated:
 * - sourcePageUrl: the web page the user was viewing (non-SuperX re-extraction target);
 * - manifestEntryUrl: the authenticated entry URL used to parse the SuperX manifest;
 * - mediaUrl: the final playback address.
 *
 * SuperX formats refresh through the manifest entry URL (never the page URL as a
 * manifest); non-SuperX formats keep the original page re-extraction flow.
 */
object PlaybackRefreshSourceResolver {
    fun resolve(
        plan: PlaybackRefreshPlan,
        sourcePageUrl: String,
        manifestEntryUrl: String,
        mediaUrl: String,
        extractorInputUrl: String? = null
    ): String? {
        val candidate = if (plan.useSuperXDetector) {
            manifestEntryUrl.trim().takeIf { it.isNotBlank() } ?: mediaUrl.trim()
        } else {
            extractorInputUrl?.takeIf(String::isNotBlank) ?: sourcePageUrl
        }
        return candidate.trim().takeIf { MediaRequestHeaderPolicy.originOf(it) != null }
    }
}
