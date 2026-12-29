package com.myAllVideoBrowser.util

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/**
 * 媒体地址可能与页面地址分属不同域名。这里只继承安全的页面请求头；Cookie 与鉴权头
 * 仅在同源时继承，或使用 yt-dlp 为具体格式返回的专用值，避免把页面凭据发给 CDN 之外的域名。
 */
object MediaRequestHeaderPolicy {
    private val blockedHeaderNames = setOf(
        "connection",
        "content-length",
        "host",
        "proxy-authorization",
        "transfer-encoding"
    )
    private val originBoundHeaderNames = setOf("authorization", "cookie")
    private const val originHeaderName = "Origin"
    private const val refererHeaderName = "Referer"

    fun fromJsonObject(json: JSONObject?): Map<String, String> {
        if (json == null) return emptyMap()
        val result = linkedMapOf<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val value = json.opt(name)?.toString().orEmpty()
            putSanitized(result, name, value)
        }
        return result
    }

    fun mergeForFormat(
        sourceHeaders: Map<String, String>,
        formatHeaders: Map<String, String>,
        sourceUrl: String,
        mediaUrl: String
    ): Map<String, String> {
        val sameOrigin = isSameOrigin(sourceUrl, mediaUrl)
        val result = linkedMapOf<String, String>()
        sourceHeaders.forEach { (name, value) ->
            if (sameOrigin || name.trim().lowercase() !in originBoundHeaderNames) {
                putSanitized(result, name, value)
            }
        }
        formatHeaders.forEach { (name, value) -> putSanitized(result, name, value) }
        return ensureOriginHeader(result, sourceUrl, mediaUrl)
    }

    fun forPlayback(
        storedHeaders: Map<String, String>,
        freshCookie: String?,
        sourcePageUrl: String? = null,
        mediaUrl: String? = null
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()
        storedHeaders.forEach { (name, value) -> putSanitized(result, name, value) }
        if (!freshCookie.isNullOrBlank()) {
            putSanitized(result, "Cookie", freshCookie)
        }
        val pageUrl = sourcePageUrl?.takeIf { originOf(it) != null }
            ?: refererUrl(result)
        return ensureOriginHeader(result, pageUrl, mediaUrl)
    }

    /** Re-applies the credential origin boundary for a concrete manifest child or redirect hop. */
    fun forTarget(
        storedHeaders: Map<String, String>,
        credentialOriginUrl: String,
        targetUrl: String
    ): Map<String, String> {
        val sameOrigin = isSameOrigin(credentialOriginUrl, targetUrl)
        val result = linkedMapOf<String, String>()
        storedHeaders.forEach { (name, value) ->
            if (sameOrigin || name.trim().lowercase() !in originBoundHeaderNames) {
                putSanitized(result, name, value)
            }
        }
        return ensureOriginHeader(result, refererUrl(result), targetUrl)
    }

    /**
     * Returns the HTTP(S) origin of [url] (`scheme://host[:port]`, default ports omitted),
     * or `null` when the value is blank, relative, or not http/https.
     */
    fun originOf(url: String?): String? {
        val parsed = url?.trim()?.toHttpUrlOrNull() ?: return null
        val defaultPort = if (parsed.scheme == "https") 443 else 80
        val portSuffix = if (parsed.port != defaultPort) ":${parsed.port}" else ""
        return "${parsed.scheme}://${parsed.host}$portSuffix"
    }

    /**
     * Returns [headers] with an `Origin` header derived from [pageUrl] when all of the
     * following hold:
     * - no non-blank `Origin` is already present;
     * - [pageUrl] and [mediaUrl] are both valid HTTP(S) URLs;
     * - the media URL is cross-origin relative to the page URL.
     *
     * The browser sends `Origin` on cross-origin CORS media requests; native HTTP clients
     * (OkHttp/Media3) do not synthesize it, so sites whose CDN checks `Origin` reject
     * segment requests unless the header is carried explicitly. Same-origin requests keep
     * their original headers, matching browser behavior.
     */
    fun ensureOriginHeader(
        headers: Map<String, String>,
        pageUrl: String?,
        mediaUrl: String?
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var hasOrigin = false
        headers.forEach { (name, value) ->
            putSanitized(result, name, value)
            if (name.trim().equals(originHeaderName, ignoreCase = true) && value.isNotBlank()) {
                hasOrigin = true
            }
        }
        if (hasOrigin) {
            return result
        }
        val pageOrigin = originOf(pageUrl) ?: return result
        val page = pageUrl?.trim()?.toHttpUrlOrNull() ?: return result
        val media = mediaUrl?.trim()?.toHttpUrlOrNull() ?: return result
        if (page.scheme == media.scheme && page.host == media.host && page.port == media.port) {
            return result
        }
        putSanitized(result, originHeaderName, pageOrigin)
        return result
    }

    private fun refererUrl(headers: Map<String, String>): String? {
        return headers.entries.firstOrNull { (name, _) ->
            name.trim().equals(refererHeaderName, ignoreCase = true)
        }?.value?.takeIf { originOf(it) != null }
    }

    private fun putSanitized(target: MutableMap<String, String>, rawName: String, rawValue: String) {
        val name = rawName.trim()
        val value = rawValue.trim()
        if (name.isEmpty() || value.isEmpty() || '\r' in name || '\n' in name ||
            '\r' in value || '\n' in value || name.lowercase() in blockedHeaderNames
        ) {
            return
        }
        target.keys.firstOrNull { it.equals(name, ignoreCase = true) }?.let(target::remove)
        target[name] = value
    }

    private fun isSameOrigin(first: String, second: String): Boolean {
        val firstUrl = first.toHttpUrlOrNull() ?: return false
        val secondUrl = second.toHttpUrlOrNull() ?: return false
        return firstUrl.scheme == secondUrl.scheme &&
            firstUrl.host == secondUrl.host &&
            firstUrl.port == secondUrl.port
    }
}
