package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import okhttp3.Headers
import okhttp3.Request

/**
 * Pure policy for reconciling media-request contexts between duplicate detections.
 *
 * Kept free of Android/ViewModel state so the timing-sensitive rules can be unit tested
 * directly:
 * - an in-flight verification for the same media URL may be upgraded by a later request
 *   with a more complete context (notably a missing `Origin`), without merging requests
 *   from different URLs or pages;
 * - duplicate candidates merging the same format identity may adopt the later context only
 *   when it is from the same source page and covers strictly more context headers;
 * - header groups are replaced as a unit, never spliced across pages/CDNs.
 */
internal object DetectionRequestContextPolicy {
    val keyHeaderNames = setOf(
        "origin",
        "referer",
        "cookie",
        "authorization",
        "user-agent"
    )

    data class VerifyMergeResult(
        val request: Request,
        val isM3u8: Boolean,
        val isMpd: Boolean
    )

    fun mergeVerifyContext(
        active: Request,
        incoming: Request,
        activeIsM3u8: Boolean,
        incomingIsM3u8: Boolean,
        activeIsMpd: Boolean,
        incomingIsMpd: Boolean
    ): VerifyMergeResult? {
        if (active.url != incoming.url) return null
        val mergedHeaders = mergeRequestHeaders(active, incoming)

        val activeOrigin = headerValue(active.headers, "origin")
        val incomingOrigin = headerValue(incoming.headers, "origin")
        val mergedOrigin = headerValue(mergedHeaders, "origin")
        val originImproved = (activeOrigin == null && mergedOrigin != null) ||
            (incomingOrigin != null && incomingOrigin != activeOrigin)
        val coverageImproved = headerCoverage(mergedHeaders) > headerCoverage(active.headers)
        val playlistFlagImproved =
            (incomingIsM3u8 && !activeIsM3u8) || (incomingIsMpd && !activeIsMpd)
        if (!originImproved && !coverageImproved && !playlistFlagImproved) {
            return null
        }

        return VerifyMergeResult(
            request = incoming.newBuilder().headers(mergedHeaders).build(),
            isM3u8 = activeIsM3u8 || incomingIsM3u8,
            isMpd = activeIsMpd || incomingIsMpd
        )
    }

    fun mergeRequestHeaders(active: Request, incoming: Request): Headers {
        val builder = Headers.Builder()
        for (i in 0 until active.headers.size) {
            builder.set(active.headers.name(i), active.headers.value(i))
        }
        for (i in 0 until incoming.headers.size) {
            builder.set(incoming.headers.name(i), incoming.headers.value(i))
        }
        return builder.build()
    }

    fun headerValue(headers: Headers, name: String): String? {
        for (i in 0 until headers.size) {
            if (headers.name(i).equals(name, ignoreCase = true)) {
                val value = headers.value(i).trim()
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }

    fun headerNames(headers: Headers): String {
        return keyHeaderNames
            .filter { headerValue(headers, it) != null }
            .sorted()
            .joinToString(",")
            .ifBlank { "none" }
    }

    fun headerCoverage(headers: Headers): Int {
        return keyHeaderNames.count { headerValue(headers, it) != null }
    }

    /**
     * Same-format context merge. Returns [existingFormat] unless [newFormat] is bound to
     * the same source page and carries a strictly larger set of context header names
     * (e.g. an Origin that was previously missing). A missing source page URL is filled
     * in as metadata without replacing the request header group.
     */
    fun chooseFormatContext(
        existingFormat: VideoFormatEntity,
        newFormat: VideoFormatEntity
    ): VideoFormatEntity {
        if (!isSameFormatContextPage(existingFormat, newFormat)) {
            return existingFormat
        }
        val existingHeaders = formatHeaderSet(existingFormat)
        val newHeaders = formatHeaderSet(newFormat)
        if (newHeaders.size > existingHeaders.size) {
            return newFormat
        }
        if (existingFormat.sourcePageUrl.isNullOrBlank() &&
            !newFormat.sourcePageUrl.isNullOrBlank()
        ) {
            return existingFormat.copy(sourcePageUrl = newFormat.sourcePageUrl)
        }
        return existingFormat
    }

    fun isSameFormatContextPage(
        existingFormat: VideoFormatEntity,
        newFormat: VideoFormatEntity
    ): Boolean {
        val existingPage = formatPageIdentity(existingFormat)
        val newPage = formatPageIdentity(newFormat)
        if (existingPage != null && newPage != null) {
            return existingPage == newPage
        }
        // 旧格式没有来源信息时允许新格式补全；旧格式已有来源而新格式缺失时不允许降级。
        return existingPage == null
    }

    fun formatPageIdentity(format: VideoFormatEntity): String? {
        val pageUrl = format.sourcePageUrl?.takeIf { MediaRequestHeaderPolicy.originOf(it) != null }
            ?: formatHeaderValue(format, "referer")
                ?.takeIf { MediaRequestHeaderPolicy.originOf(it) != null }
        return pageUrl?.let(MediaUrlIdentity::of)
    }

    fun formatHeaderValue(format: VideoFormatEntity, name: String): String? {
        for (headers in listOfNotNull(format.manifestRequestHeaders, format.httpHeaders)) {
            val value = headers.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value
                ?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    fun formatHeaderSet(format: VideoFormatEntity): Set<String> {
        return keyHeaderNames
            .filter { formatHeaderValue(format, it) != null }
            .toSet()
    }

    fun formatHeaderNames(format: VideoFormatEntity): String {
        return formatHeaderSet(format).sorted().joinToString(",").ifBlank { "none" }
    }
}
