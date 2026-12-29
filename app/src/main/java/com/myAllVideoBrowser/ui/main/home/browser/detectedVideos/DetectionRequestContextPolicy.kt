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
 *   1. it fully contains the old key-header set (per independent header group) and adds
 *      at least one key header, with unchanged credential values; or
 *   2. its playback credentials/segments were actually verified valid
 *      (`segmentVerified == true`, same source only). Manifest parsing success is NOT
 *      segment verification. This parameter is currently a reserved capability with no
 *      production caller and must not be passed as true for manifest parse success.
 * - Equivalent contexts keep the existing result; incomparable contexts, lost auth
 *   fields, changed credential values (without verification), invalid/malformed source
 *   fields, conflicting sources and page-generation changes keep the existing result.
 * - Source validation applies only to upgrade/merge decisions; missing source information
 *   is treated as unknown (not as a conflict) and never deletes an existing candidate.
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

    private enum class ContextRelation {
        EQUAL,
        UPGRADE,
        REJECT
    }

    private data class SourceInfo(
        val valid: Boolean,
        val origin: String?,
        val pageIdentity: String? = null
    )

    private data class FormatContextGroups(
        /** null means `manifestRequestHeaders` was not stored explicitly. */
        val entryFields: Map<String, String>?,
        val mediaFields: Map<String, String>
    )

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
        val existingFields = contextFields(active.headers)
        val incomingFields = contextFields(incoming.headers)
        if (existingFields == incomingFields) return null
        if (compareContextFields(existingFields, incomingFields, incomingSegmentVerified) !=
            ContextRelation.UPGRADE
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
     * the same source and every independent request-header group (manifest entry and
     * final media) is equal or upgraded, with at least one group upgraded.
     *
     * The entry group and media group are never unioned into a single field set: a field
     * gained in one group cannot mask an authentication/field loss in the other group.
     * The adopted format is still taken as one complete unit (no header splicing).
     */
    fun chooseFormatContext(
        existingFormat: VideoFormatEntity,
        newFormat: VideoFormatEntity,
        newContextSegmentVerified: Boolean = false
    ): VideoFormatEntity {
        if (!isSameFormatContextPage(existingFormat, newFormat)) {
            return existingFormat
        }
        val existingGroups = formatContextGroups(existingFormat)
        val incomingGroups = formatContextGroups(newFormat)
        if (existingGroups == incomingGroups) {
            return backfillSourcePage(existingFormat, newFormat)
        }

        val mediaRelation = compareContextFields(
            existingGroups.mediaFields,
            incomingGroups.mediaFields,
            newContextSegmentVerified
        )
        val entryRelation = compareEntryGroup(
            existingGroups.entryFields,
            incomingGroups.entryFields,
            newContextSegmentVerified
        )
        val adopted = when {
            !newContextSegmentVerified &&
                (mediaRelation == ContextRelation.REJECT ||
                    entryRelation == ContextRelation.REJECT) -> false

            !newContextSegmentVerified &&
                mediaRelation != ContextRelation.UPGRADE &&
                entryRelation != ContextRelation.UPGRADE -> false

            else -> true
        }
        if (adopted) {
            return newFormat
        }
        return backfillSourcePage(existingFormat, newFormat)
    }

    fun isSameFormatContextPage(
        existingFormat: VideoFormatEntity,
        newFormat: VideoFormatEntity
    ): Boolean {
        val existingSource = formatSourceInfo(existingFormat)
        val newSource = formatSourceInfo(newFormat)
        if (!existingSource.valid || !newSource.valid) {
            return false
        }
        if (existingSource.origin != null && newSource.origin != null &&
            existingSource.origin != newSource.origin
        ) {
            return false
        }
        val existingPage = existingSource.pageIdentity
        val newPage = newSource.pageIdentity
        if (existingPage != null && newPage != null) {
            return existingPage == newPage
        }
        // 旧格式没有来源信息时允许新格式补全；旧格式已有来源而新格式缺失时保守保留旧格式。
        return existingPage == null
    }

    fun formatPageIdentity(format: VideoFormatEntity): String? {
        val source = formatSourceInfo(format)
        return source.takeIf { it.valid }?.pageIdentity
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
        val groups = formatContextGroups(format)
        return (groups.mediaFields.keys + groups.entryFields.orEmpty().keys).toSet()
    }

    fun formatHeaderNames(format: VideoFormatEntity): String {
        return formatHeaderSet(format).sorted().joinToString(",").ifBlank { "none" }
    }

    internal fun isSameContextSource(existing: Headers, incoming: Headers): Boolean {
        val existingSource = parseRequestSource(existing)
        val incomingSource = parseRequestSource(incoming)
        if (!existingSource.valid || !incomingSource.valid) {
            return false
        }
        val existingOrigin = existingSource.origin
        val incomingOrigin = incomingSource.origin
        if (existingOrigin != null && incomingOrigin != null &&
            existingOrigin != incomingOrigin
        ) {
            return false
        }
        // Missing source on one side is unknown, not a conflict.
        return true
    }

    /**
     * Core adoption rule shared by verification upgrades and duplicate-format merges.
     * Callers must already have rejected source conflicts and page-generation changes.
     * This is a reserved capability: no production caller passes verified=true yet.
     */
    internal fun shouldAdoptIncomingContext(
        existing: Map<String, String>,
        incoming: Map<String, String>,
        incomingSegmentVerified: Boolean
    ): Boolean = compareContextFields(
        existing,
        incoming,
        incomingSegmentVerified
    ) == ContextRelation.UPGRADE

    private fun compareContextFields(
        existing: Map<String, String>,
        incoming: Map<String, String>,
        verified: Boolean
    ): ContextRelation {
        if (existing == incoming) return ContextRelation.EQUAL
        if (verified) return ContextRelation.UPGRADE

        val existingKeys = existing.keys
        val incomingKeys = incoming.keys
        if (existingKeys.isEmpty()) {
            return if (incomingKeys.isNotEmpty()) ContextRelation.UPGRADE else ContextRelation.EQUAL
        }
        if (incomingKeys.isEmpty()) return ContextRelation.REJECT
        // Missing any old key field or having a different key-field set is incomparable:
        // keep the existing context.
        if (!incomingKeys.containsAll(existingKeys)) return ContextRelation.REJECT
        if (incomingKeys.size == existingKeys.size) {
            // Same key set but different values: not an upgrade; keep the existing context.
            return ContextRelation.REJECT
        }
        // Strict superset of key fields: credentials that exist on both sides must be
        // unchanged; changed credentials are never spliced and need verified evidence.
        for (name in credentialHeaderNames) {
            val existingValue = existing[name] ?: continue
            val incomingValue = incoming[name] ?: continue
            if (existingValue != incomingValue) return ContextRelation.REJECT
        }
        return ContextRelation.UPGRADE
    }

    private fun compareEntryGroup(
        existing: Map<String, String>?,
        incoming: Map<String, String>?,
        verified: Boolean
    ): ContextRelation {
        if (existing == null && incoming == null) return ContextRelation.EQUAL
        if (existing != null && incoming == null) {
            // 显式清单入口请求头组消失视为降级，除非未来有已验证反馈。
            return if (verified) ContextRelation.UPGRADE else ContextRelation.REJECT
        }
        if (existing == null && incoming != null) {
            if (incoming.isEmpty()) return ContextRelation.EQUAL
            return compareContextFields(emptyMap(), incoming, verified)
        }
        return compareContextFields(existing.orEmpty(), incoming.orEmpty(), verified)
    }

    private fun backfillSourcePage(
        existingFormat: VideoFormatEntity,
        newFormat: VideoFormatEntity
    ): VideoFormatEntity {
        if (existingFormat.sourcePageUrl.isNullOrBlank() &&
            !newFormat.sourcePageUrl.isNullOrBlank()
        ) {
            // Metadata-only backfill; the existing request header groups stay untouched.
            return existingFormat.copy(sourcePageUrl = newFormat.sourcePageUrl)
        }
        return existingFormat
    }

    private fun contextFields(headers: Headers): Map<String, String> {
        val fields = linkedMapOf<String, String>()
        for (name in orderedContextHeaderNames) {
            val values = headerValues(headers, name)
                .map { canonicalFieldValue(name, it) }
                .distinct()
            if (values.isNotEmpty()) {
                fields[name] = values.joinToString(" | ")
            }
        }
        return fields
    }

    private fun contextFieldsFromMap(headers: Map<String, String>): Map<String, String> {
        val fields = linkedMapOf<String, String>()
        for (name in orderedContextHeaderNames) {
            val values = headers.entries
                .filter { it.key.trim().equals(name, ignoreCase = true) }
                .mapNotNull { it.value.trim().takeIf { value -> value.isNotEmpty() } }
                .map { canonicalFieldValue(name, it) }
                .distinct()
            if (values.isNotEmpty()) {
                fields[name] = values.joinToString(" | ")
            }
        }
        return fields
    }

    private fun formatContextGroups(format: VideoFormatEntity): FormatContextGroups {
        return FormatContextGroups(
            entryFields = format.manifestRequestHeaders?.let { contextFieldsFromMap(it) },
            mediaFields = contextFieldsFromMap(format.httpHeaders.orEmpty())
        )
    }

    private fun parseRequestSource(headers: Headers): SourceInfo {
        val origins = linkedSetOf<String>()
        for (name in listOf("origin", "referer")) {
            for (value in headerValues(headers, name)) {
                val origin = MediaRequestHeaderPolicy.originOf(value)
                    ?: return SourceInfo(valid = false, origin = null)
                origins.add(origin)
            }
        }
        if (origins.size > 1) {
            // 同一个请求内的 Origin 与 Referer（或多个同名值）互相冲突。
            return SourceInfo(valid = false, origin = null)
        }
        return SourceInfo(valid = true, origin = origins.firstOrNull())
    }

    private fun formatSourceInfo(format: VideoFormatEntity): SourceInfo {
        val origins = linkedSetOf<String>()
        var pageIdentity: String? = null

        val sourcePageUrl = format.sourcePageUrl?.trim()
        if (!sourcePageUrl.isNullOrEmpty()) {
            val origin = MediaRequestHeaderPolicy.originOf(sourcePageUrl)
                ?: return SourceInfo(valid = false, origin = null)
            origins.add(origin)
            pageIdentity = MediaUrlIdentity.of(sourcePageUrl)
        }

        val groups = listOfNotNull(format.manifestRequestHeaders, format.httpHeaders)
        for (group in groups) {
            for (name in listOf("origin", "referer")) {
                val values = group.entries
                    .filter { it.key.trim().equals(name, ignoreCase = true) }
                    .map { it.value.trim() }
                    .filter { it.isNotEmpty() }
                for (value in values) {
                    val origin = MediaRequestHeaderPolicy.originOf(value)
                        ?: return SourceInfo(valid = false, origin = null)
                    origins.add(origin)
                    if (name == "referer" && pageIdentity == null) {
                        pageIdentity = MediaUrlIdentity.of(value)
                    }
                }
            }
        }
        if (origins.size > 1) {
            // 单个格式内 sourcePageUrl / 清单头 / 媒体头之间来源不一致。
            return SourceInfo(valid = false, origin = null)
        }
        return SourceInfo(
            valid = true,
            origin = origins.firstOrNull(),
            pageIdentity = pageIdentity
        )
    }

    private fun headerValues(headers: Headers, name: String): List<String> {
        val values = mutableListOf<String>()
        for (i in 0 until headers.size) {
            if (headers.name(i).equals(name, ignoreCase = true)) {
                val value = headers.value(i).trim()
                if (value.isNotEmpty()) values.add(value)
            }
        }
        return values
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
