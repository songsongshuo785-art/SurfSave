package com.myAllVideoBrowser.util.downloaders.super_x_downloader

import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.myAllVideoBrowser.util.downloaders.SelectedFormatSelector

internal data class SuperXDownloadSource(
    val url: String,
    val headers: Map<String, String>,
    val formatId: String?,
    val videoCodec: String?
)

internal object SuperXDownloadSourceResolver {
    fun resolve(videoInfo: VideoInfo): SuperXDownloadSource {
        val selectedFormat = SelectedFormatSelector.select(videoInfo, "superx")
        val resolvedMediaUrl = selectedFormat.manifestUrl
            ?.takeIf { it.isNotBlank() }
            ?: selectedFormat.url?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException(
                "The selected media format has no manifest or media URL for SuperX download."
            )
        val requestUrl = selectedFormat.manifestRequestUrl
            ?.takeIf { it.isNotBlank() }
            ?: resolvedMediaUrl
        val baseHeaders = selectedFormat.manifestRequestHeaders
            ?: selectedFormat.httpHeaders.orEmpty()
        val requestHeaders = MediaRequestHeaderPolicy.ensureOriginHeader(
            baseHeaders,
            selectedFormat.sourcePageUrl,
            requestUrl
        )
        val pageOrigin = MediaRequestHeaderPolicy.originOf(selectedFormat.sourcePageUrl)
        val requestOrigin = MediaRequestHeaderPolicy.originOf(requestUrl)
        if (pageOrigin != null && requestOrigin != null && pageOrigin != requestOrigin &&
            requestHeaders.keys.none { it.equals("Origin", ignoreCase = true) }
        ) {
            AppLogger.w(
                "DOWNLOAD_SOURCE: missing_origin formatHost=${requestUrl.toHttpUrlOrNull()?.host ?: "unknown"} " +
                    "formatId=${selectedFormat.formatId ?: "unknown"}"
            )
        }

        AppLogger.d(
            "DOWNLOAD_SOURCE: formatHost=${requestUrl.toHttpUrlOrNull()?.host ?: "unknown"} " +
                "pageHost=${(selectedFormat.sourcePageUrl ?: selectedFormat.httpHeaders?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value).orEmpty().toHttpUrlOrNull()?.host ?: "unknown"} " +
                "formatId=${selectedFormat.formatId ?: "unknown"} " +
                "headers=${requestHeaders.keys.sorted().joinToString(",").ifBlank { "none" }}"
        )
        return SuperXDownloadSource(
            url = requestUrl,
            headers = requestHeaders,
            formatId = selectedFormat.formatId,
            videoCodec = selectedFormat.vcodec
        )
    }
}
