package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import okhttp3.Headers
import okhttp3.Request

/**
 * Pure policy for reconciling media-request contexts between duplicate detections.
 *
 * Design constraints:
 * - Never splice headers from two requests/formats together. A candidate always adopts
 *   the complete context of one detection (or keeps the existing one).
 * - Never use a fixed priority such as "Origin beats Cookie": a newer context that is
 *   missing credentials must not silently discard a working authenticated context.
 * - A newer context may replace the old one only when it is from the same source and:
 *   1. it fully contains the old key-header set and adds at least one key header, with
 *      unchanged credential values; or
 *   2. its playback credentials/segments were actually verified valid
 *      (`incomingSegmentVerified == true`, same source only). Manifest parsing success is
 *      NOT segment verification and callers must not pass `true` for it.
 * - Equivalent contexts keep the existing result; incomparable contexts, lost auth
 *   fields, changed credential values (without verification) and source conflicts keep
 *   the existing result.
 */
internal object DetectionRequestContextPolicy {
    private val orderedContextHeaderNames = listOf(
        "origin",
        "referer",
        "cookie",
        "authorization",
        "user-agent"
    )
    val keyHeaderNames: Set<String> = orderedContextHeaderNames.toSet()
    private val credentialHeaderNames = listOf("cookie", "authorization")

    data class VerifyMergeResult(
        val request: Request,
        val isM3u8: Boolean,
        val isMpd: Boolean
    )

    /**
     * Returns the upgraded verification context when [incoming] may replace [active] for
     * the same media URL. The returned request is always [incoming] unchanged (no header
     * splicing). Source conflicts and page-generation checks are enforced by the caller
     * and here via [isSameContextSource].
     */
    fun mergeVerifyContext(
        active: Request,
        incoming: Request,
        activeIsM3u8: Boolean,
        incomingIsM3u8: Boolean,
        activeIsMpd: Boolean,
        incomingIsMpd: Boolean,
        incomingSegmentVerified: Boolean = false
    ): VerifyMergeResult? {
        if (active.url != incoming.url) return null
        if (!isSameContextSource(active.headers, incoming.headers)) return null
        if (!shouldAdoptIncomingContext(
                existing = contextFields(active.headers),
                incoming = contextFields(incoming.headers),
                incomingSegmentVerified = incomingSegmentVerified
            )
        ) {
            return null
        }
        return VerifyMergeResult(
            request = incoming,
            isM3u8 = activeIsM3u8 || incomingIsM3u8,
            isMpd = activeIsMpd || incomingIsMpd
        )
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
        return orderedContextHeaderNames
            .filter { headerValue(headers, it) != null }
            .sorted()
            .joinToString(",")
            .ifBlank { "none" }
    }

    fun headerCoverage(headers: Headers): Int = contextFields(headers).size

    /**
     * Same-format context merge. Returns [existingFormat] unless [newFormat] is bound to
     * the same source page/source origin and satisfies [shouldAdoptIncomingContext].
     * The adopted format's header groups (`httpHeaders`, `manifestRequestHeaders`,
     * `manifestRequestUrl`, `sourcePageUrl`) are taken as one unit.
     */
    fun chooseFormatContext(
        existingFormat: VideoFormatEntity,
        newFormat: VideoFormatEntity,
        newContextSegmentVerified: Boolean = false
    ): VideoFormatEntity {
        if (!isSameFormatContextPage(existingFormat, newFormat)) {
            return existingFormat
        }
        val adopted = if (shouldAdoptIncomingContext(
                existing = formatContextFields(existingFormat),
                incoming = formatContextFields(newFormat),
                incomingSegmentVerified = newContextSegmentVerified
            )
        ) {
            newFormat
        } else {
            existingFormat
        }
        if (adopted === newFormat) {
            return newFormat
        }
        if (existingFormat.sourcePageUrl.isNullOrBlank() &&
            !newFormat.sourcePageUrl.isNullOrBlank()
        ) {
            // Metadata-only backfill; the existing request header groups stay untouched.
            return existingFormat.copy(sourcePageUrl = newFormat.sourcePageUrl)
        }
        return existingFormat
    }

    fun isSameFormatContextPage(
        existingFormat: VideoFormatEntity,
        newFormat: VideoFormatEntity
    ): Boolean {
        val existingOrigins = formatSourceOrigins(existingFormat)
        val newOrigins = formatSourceOrigins(newFormat)
        if (existingOrigins.isNotEmpty() && newOrigins.isNotEmpty() &&
            existingOrigins.intersect(newOrigins).isEmpty()
        ) {
            return false
        }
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
        return orderedContextHeaderNames
            .filter { formatContextFields(format).containsKey(it) }
            .toSet()
    }

    fun formatHeaderNames(format: VideoFormatEntity): String {
        return formatHeaderSet(format).sorted().joinToString(",").ifBlank { "none" }
    }

    internal fun isSameContextSource(existing: Headers, incoming: Headers): Boolean {
        val existingOrigins = requestSourceOrigins(existing)
        val incomingOrigins = requestSourceOrigins(incoming)
        if (existingOrigins.isNotEmpty() && incomingOrigins.isNotEmpty() &&
            existingOrigins.intersect(incomingOrigins).isEmpty()
        ) {
            return false
        }
        return true
    }

    /**
     * Core adoption rule shared by verification upgrades and duplicate-format merges.
     * Callers must already have rejected source conflicts and page-generation changes.
     */
    internal fun shouldAdoptIncomingContext(
        existing: Map<String, String>,
        incoming: Map<String, String>,
        incomingSegmentVerified: Boolean
    ): Boolean {
        if (existing == incoming) return false
        if (incomingSegmentVerified) return true

        val existingKeys = existing.keys
        val incomingKeys = incoming.keys
        if (existingKeys.isEmpty()) return incomingKeys.isNotEmpty()
        if (incomingKeys.isEmpty()) return false
        // Missing any old key field (especially Cookie/Authorization) or having a
        // different key-field set is incomparable: keep the existing context.
        if (!incomingKeys.containsAll(existingKeys)) return false
        if (incomingKeys.size == existingKeys.size) return false

        // Strict superset of key fields: credentials that exist on both sides must be
        // unchanged; a changed credential is never spliced and needs verified evidence.
        for (name in credentialHeaderNames) {
            val existingValue = existing[name] ?: continue
            val incomingValue = incoming[name] ?: continue
            if (existingValue != incomingValue) return false
        }
        return true
    }

    private fun contextFields(headers: Headers): Map<String, String> {
        val fields = linkedMapOf<String, String>()
        for (name in orderedContextHeaderNames) {
            val value = headerValue(headers, name) ?: continue
            fields[name] = canonicalFieldValue(name, value)
        }
        return fields
    }

    private fun formatContextFields(format: VideoFormatEntity): Map<String, String> {
        val fields = linkedMapOf<String, String>()
        val headerGroups = listOfNotNull(format.manifestRequestHeaders, format.httpHeaders)
        for (name in orderedContextHeaderNames) {
            val values = headerGroups.mapNotNull { headers ->
                headers.entries
                    .firstOrNull { it.key.equals(name, ignoreCase = true) }
                    ?.value
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { canonicalFieldValue(name, it) }
            }.distinct()
            if (values.isNotEmpty()) {
                fields[name] = values.joinToString(" | ")
            }
        }
        return fields
    }

    private fun requestSourceOrigins(headers: Headers): Set<String> {
        val origins = linkedSetOf<String>()
        headerValue(headers, "origin")
            ?.let { MediaRequestHeaderPolicy.originOf(it) }
            ?.let(origins::add)
        headerValue(headers, "referer")
            ?.let { MediaRequestHeaderPolicy.originOf(it) }
            ?.let(origins::add)
        return origins
    }

    private fun formatSourceOrigins(format: VideoFormatEntity): Set<String> {
        val origins = linkedSetOf<String>()
        format.sourcePageUrl
            ?.let { MediaRequestHeaderPolicy.originOf(it) }
            ?.let(origins::add)
        formatHeaderValue(format, "origin")
            ?.let { MediaRequestHeaderPolicy.originOf(it) }
            ?.let(origins::add)
        formatHeaderValue(format, "referer")
            ?.let { MediaRequestHeaderPolicy.originOf(it) }
            ?.let(origins::add)
        return origins
    }

    private fun canonicalFieldValue(name: String, value: String): String {
        if (name != "cookie") return value.trim()
        return value.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sorted()
            .joinToString("; ")
    }
}
