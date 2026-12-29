package com.myAllVideoBrowser.util.media

import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import com.myAllVideoBrowser.util.PlaybackRequestContextPolicy
import com.myAllVideoBrowser.util.media.adapters.telegram.TelegramDownloadPolicy
import java.util.Collections

/**
 * A selection is an immutable snapshot. The candidate may continue to merge in the background.
 * Do not serialize this object into another store. Room already persists the selected format.
 */
internal class MediaSelection private constructor(
    private val selected: VideoFormatEntity,
    val resolution: DownloadStrategyResolution,
    val sourcePageUrl: String?,
    val mediaUrl: String?,
    val selectionKey: String
) {
    val strategy get() = resolution.strategy
    val isSuperX get() = strategy == DownloadStrategy.HLS_MANIFEST ||
        strategy == DownloadStrategy.DASH_MANIFEST
    val extractorInputUrl get() = resolution.extractorInputUrl?.takeIf {
        strategy == DownloadStrategy.YTDLP_FORMAT || strategy == DownloadStrategy.PAGE_EXTRACTOR
    }
    val manifestEntryUrl get() = selected.manifestRequestUrl?.takeIf(String::isNotBlank)
        ?: selected.manifestUrl?.takeIf(String::isNotBlank) ?: mediaUrl

    // VideoFormatEntity.id is mutable. Do not expose the stored instance to a caller.
    fun format(): VideoFormatEntity = selected.copy()

    fun headers(
        freshCookie: (String) -> String? = { null },
        forceEmpty: Boolean = false
    ): PlaybackRequestContextPolicy.HeaderGroups = PlaybackRequestContextPolicy.resolveHeaderGroups(
        format = selected,
        originalUrl = sourcePageUrl.orEmpty(),
        detectedBySuperX = isSuperX,
        mediaUrl = requireNotNull(mediaUrl) { "Selected format has no media URL" },
        freshCookie = freshCookie,
        forceEmpty = forceEmpty
    )

    fun queueSnapshot(candidate: VideoInfo, id: String, title: String): VideoInfo {
        check(resolution.isValid) { "Invalid selected format" }
        val stored = selected.copy(
            url = if (strategy == DownloadStrategy.DIRECT_HTTP) mediaUrl else selected.url,
            downloadStrategy = strategy.name,
            sourcePageUrl = sourcePageUrl,
            extractorInputUrl = extractorInputUrl
        )
        // Keep only relevant display metadata. The selected format owns its credential groups.
        val display = candidate.downloadUrls.filter {
            it.url == sourcePageUrl || it.url == mediaUrl || it.url == extractorInputUrl
        }.map {
            it.copy(
                headers = MediaRequestHeaderPolicy.forTarget(it.headers, "", it.url),
                body = null
            )
        }
        return candidate.copy(
            id = id, title = title, formats = VideFormatEntityList(listOf(stored)),
            downloadUrls = display,
            isRegularDownload = strategy == DownloadStrategy.DIRECT_HTTP,
            isDetectedBySuperX = isSuperX
        )
    }

    companion object {
        fun fromCandidate(
            candidate: VideoInfo,
            key: String?,
            forQueue: Boolean = false
        ): MediaSelection? {
            val format = FormatIdentity.find(candidate, key) ?: return null
            val prepared = if (forQueue) {
                TelegramDownloadPolicy.prepareFormatForQueue(candidate.originalUrl, format)
            } else format
            val result = resolve(candidate, prepared)
            return result.takeIf {
                it.resolution.isValid && (it.mediaUrl != null || it.extractorInputUrl != null)
            }
        }

        /** Only the persisted-task adapter may override an ambiguous, unstamped legacy strategy. */
        fun resolve(
            video: VideoInfo,
            format: VideoFormatEntity,
            resolution: DownloadStrategyResolution = DownloadStrategyResolver.resolve(video, format)
        ): MediaSelection {
            val direct = resolution.strategy == DownloadStrategy.DIRECT_HTTP
            val manifest = resolution.strategy == DownloadStrategy.HLS_MANIFEST ||
                resolution.strategy == DownloadStrategy.DASH_MANIFEST
            val media = format.url?.takeIf(String::isNotBlank)
                ?: format.manifestUrl?.takeIf { !direct && it.isNotBlank() }
                ?: format.manifestRequestUrl?.takeIf { manifest && it.isNotBlank() }
                ?: video.firstUrlToString.takeIf {
                    direct && it.isNotBlank() && resolution.provenance == DownloadStrategyProvenance.LEGACY
                }
            val legacyHeaders = if (direct && format.httpHeaders == null && media != null) {
                video.downloadUrls.firstOrNull { it.url == media }?.let {
                    MediaRequestHeaderPolicy.forTarget(it.headers, it.url, media)
                }
            } else null
            val page = format.sourcePageUrl.httpUrl() ?: if (!manifest) {
                resolution.extractorInputUrl.httpUrl() ?: video.originalUrl.httpUrl()
            } else null
            val frozen = format.copy(
                httpHeaders = freeze(format.httpHeaders ?: legacyHeaders),
                manifestRequestHeaders = freeze(format.manifestRequestHeaders),
                sourcePageUrl = page
            )
            return MediaSelection(frozen, resolution, page, media, FormatIdentity.of(video, format))
        }

        private fun String?.httpUrl(): String? = this?.takeIf {
            MediaRequestHeaderPolicy.originOf(it) != null
        }

        private fun freeze(headers: Map<String, String>?): Map<String, String>? =
            headers?.let { Collections.unmodifiableMap(LinkedHashMap(it)) }
    }
}
