package com.myAllVideoBrowser.util.downloaders.super_x_downloader

import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.downloaders.DownloadEngineKind
import com.myAllVideoBrowser.util.downloaders.SelectedFormatSelector
import com.myAllVideoBrowser.util.media.MediaSelection
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class SuperXDownloadSource(
    val url: String,
    val headers: Map<String, String>,
    val formatId: String?,
    val videoCodec: String?
)

internal object SuperXDownloadSourceResolver {
    fun resolve(videoInfo: VideoInfo): SuperXDownloadSource =
        resolve(SelectedFormatSelector.restore(videoInfo, DownloadEngineKind.SUPERX))

    fun resolve(selection: MediaSelection): SuperXDownloadSource {
        require(selection.isSuperX)
        val selectedFormat = selection.format()
        val context = selection.headers()
        val requestUrl = context.manifestEntryUrl
        val requestHeaders = context.manifestEntryHeaders
        AppLogger.d(
            "DOWNLOAD_SOURCE: formatHost=${requestUrl.toHttpUrlOrNull()?.host ?: "unknown"} " +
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
