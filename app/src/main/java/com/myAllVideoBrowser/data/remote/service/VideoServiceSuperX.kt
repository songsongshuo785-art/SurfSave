package com.myAllVideoBrowser.data.remote.service

import com.myAllVideoBrowser.data.local.model.VideoInfoWrapper
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.MediaCodecClassifier
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.ScopedHttpRequestExecutor
import com.myAllVideoBrowser.util.hls_parser.HlsPlaylistParser
import com.myAllVideoBrowser.util.hls_parser.MpdPlaylistParser
import com.myAllVideoBrowser.util.media.DownloadStrategy
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.time.Duration

/**
 * A dedicated service that parses HLS (.m3u8) and MPD (.mpd) manifests
 * to discover available video and audio streams. It uses efficient, in-app
 * parsers instead of FFprobe for speed and reliability.
 */
class VideoServiceSuperX(
    private val client: OkHttpProxyClient
) : VideoService {

    companion object {
        internal fun confirmedHlsPlaylistContent(content: String): String? {
            val normalized = normalizeManifestContent(content)
            return normalized.takeIf { it.startsWith("#EXTM3U") }
        }

        private fun normalizeManifestContent(content: String): String {
            return content.trimStart().removePrefix("\uFEFF").trimStart()
        }
    }

    override fun getVideoInfo(
        url: Request, isM3u8: Boolean, isMpd: Boolean,
        isAudioCheck: Boolean
    ): VideoInfoWrapper? {
        if (!(isM3u8 || isMpd)) {
            return null
        }

        return try {
            handlePlaylistUrl(url, isM3u8, isMpd)
        } catch (e: Throwable) {
            AppLogger.d("PlaylistService Error: Failed to parse manifest. error=${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Fetches the manifest content and delegates parsing to the appropriate
     * HLS or MPD parsing function based on the URL.
     */
    private fun handlePlaylistUrl(
        url: Request,
        isM3u8: Boolean,
        isMpd: Boolean
    ): VideoInfoWrapper? {
        val credentialOriginUrl = url.url.toString()
        val sourceHeaders = url.headers.toMap()
        val sourcePageUrl = sourceHeaders.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { MediaRequestHeaderPolicy.originOf(it) != null }
        val originHeaders = MediaRequestHeaderPolicy.forTarget(
            storedHeaders = sourceHeaders,
            credentialOriginUrl = credentialOriginUrl,
            targetUrl = credentialOriginUrl
        )
        AppLogger.d("PlaylistService: Fetching manifest from host=${url.url.host}")

        // 1. Fetch the manifest content
        val responsePayload = ScopedHttpRequestExecutor.execute(
            client = client.getProxyOkHttpClient(),
            targetUrl = credentialOriginUrl,
            headers = originHeaders,
            credentialOriginUrl = credentialOriginUrl
        ).use { response ->
            val content = response.body.string()
            if (!response.isSuccessful || content.isEmpty()) {
                throw IOException(
                    "Failed to download playlist host=${response.request.url.host}. HTTP ${response.code}"
                )
            }
            ManifestResponse(
                content = content,
                contentType = response.header("Content-Type").orEmpty(),
                finalUrl = response.request.url.toString()
            )
        }
        val manifestHeaders = MediaRequestHeaderPolicy.forTarget(
            storedHeaders = originHeaders,
            credentialOriginUrl = credentialOriginUrl,
            targetUrl = responsePayload.finalUrl
        )

        // 2. Determine playlist type and parse
        return if (isM3u8) {
            val playlistContent = confirmedHlsPlaylistContent(responsePayload.content)
            if (playlistContent == null) {
                AppLogger.w(
                    "PlaylistService: Rejected HLS candidate without #EXTM3U header " +
                        "host=${responsePayload.finalUrl.toHttpUrlOrNull()?.host ?: "unknown"} " +
                        "(${responsePayload.contentType.ifBlank { "unknown content type" }})"
                )
                return null
            }
            AppLogger.d("PlaylistService: Detected HLS manifest.")
            val manifest = HlsPlaylistParser.parse(playlistContent, responsePayload.finalUrl)
            parseHlsManifest(
                manifest = manifest,
                headers = manifestHeaders,
                requestHeaders = originHeaders,
                credentialOriginUrl = credentialOriginUrl,
                sourcePageUrl = sourcePageUrl
            )
        } else if (isMpd) {
            AppLogger.d("PlaylistService: Detected MPD manifest.")
            val manifest = MpdPlaylistParser.parse(
                normalizeManifestContent(responsePayload.content),
                responsePayload.finalUrl
            )
            parseMpdManifest(
                manifest = manifest,
                headers = manifestHeaders,
                requestHeaders = originHeaders,
                credentialOriginUrl = credentialOriginUrl,
                sourcePageUrl = sourcePageUrl
            )
        } else {
            AppLogger.w("PlaylistService: URL was flagged as a playlist but extension is not .m3u8 or .mpd.")
            null
        }
    }

    private data class ManifestResponse(
        val content: String,
        val contentType: String,
        val finalUrl: String
    )

    private fun parseHlsManifest(
        manifest: HlsPlaylistParser.HlsPlaylist,
        headers: Map<String, String>,
        requestHeaders: Map<String, String>,
        credentialOriginUrl: String,
        sourcePageUrl: String?
    ): VideoInfoWrapper? {
        val formats = mutableListOf<VideoFormatEntity>()
        val manifestHeaders = MediaRequestHeaderPolicy.ensureOriginHeader(
            headers,
            sourcePageUrl,
            manifest.baseUri
        )
        val resolvedRequestHeaders = MediaRequestHeaderPolicy.ensureOriginHeader(
            requestHeaders,
            sourcePageUrl,
            credentialOriginUrl
        )
        val title: String
        var duration: Long
        val isLive: Boolean

        when (manifest) {
            is HlsPlaylistParser.MasterPlaylist -> {
                title = "HLS Stream"
                // Get duration and live status from the first child playlist
                val firstMediaPlaylist = fetchFirstMediaPlaylist(
                    manifest = manifest,
                    headers = resolvedRequestHeaders,
                    credentialOriginUrl = credentialOriginUrl
                )
                isLive = firstMediaPlaylist?.hasEndList == false
                duration =
                    if (isLive) 0L else (firstMediaPlaylist?.totalDuration?.times(1000))?.toLong()
                        ?: 0L

                if (manifest.variants.isEmpty()) {
                    AppLogger.d("HLS Parse: Master playlist has no variants.")
                    return null
                }

                // --- Handle Separate Audio and Video ---

                // 1. Find all available audio renditions, grouping them by their GROUP-ID.
                val audioRenditionsByGroup: Map<String, List<HlsPlaylistParser.HlsRendition>> =
                    manifest.alternateRenditions
                        .filter { it.type == HlsPlaylistParser.RenditionType.AUDIO && it.url != null }
                        .groupBy { it.groupId }

                // 2. Process each video variant
                manifest.variants.mapNotNullTo(formats) { variant ->
                    val height = variant.resolution?.split("x")?.getOrNull(1)?.toIntOrNull() ?: 0
                    val width = variant.resolution?.split("x")?.getOrNull(0)?.toIntOrNull() ?: 0

                    // This is a video-only or muxed video variant.
                    if (width > 0 && height > 0) {
                        val videoUrl = variant.url // The URL to the video media playlist

                        // Find the best associated audio rendition using the variant's audio group ID.
                        val audioGroupId = variant.audioGroupId
                        val associatedAudioRendition =
                            audioRenditionsByGroup[audioGroupId]?.firstOrNull()
                        val audioUrl = associatedAudioRendition?.url
                        val combinedBitrate = variant.bandwidth + (associatedAudioRendition?.bandwidth
                            ?: 0)

                        VideoFormatEntity(
                            formatId = "hls-${height}p-${variant.bandwidth}",
                            format = "hls-${height}p-${variant.bandwidth}",
                            formatNote = "${height}p",
                            // 盖章：由 SuperX 自己的 HLS 解析产生（format-local 强证据）。
                            downloadStrategy = DownloadStrategy.HLS_MANIFEST.name,
                            ext = "mp4",
                            vcodec = MediaCodecClassifier.firstVideoCodec(variant.codecs)
                                ?: "unknown",
                            // If we have separate audio, its codec is in the rendition tag.
                            acodec = MediaCodecClassifier.firstAudioCodec(
                                associatedAudioRendition?.codecs ?: variant.codecs
                            ) ?: "unknown",
                            // Keep the resolved URL and scoped headers for playback/inspection.
                            url = manifest.baseUri,
                            manifestUrl = manifest.baseUri,
                            protocol = "m3u8_native",
                            // Store the specific media playlist URLs if needed for later selection.
                            // We will use the formatId to find these again.
                            videoOnlyUrl = videoUrl,
                            audioOnlyUrl = audioUrl,
                            httpHeaders = manifestHeaders,
                            // Downloading starts from the authenticated entry request, then every
                            // redirect/child/segment re-applies the origin credential boundary.
                            manifestRequestUrl = credentialOriginUrl,
                            manifestRequestHeaders = resolvedRequestHeaders,
                            sourcePageUrl = sourcePageUrl,
                            height = height,
                            width = width,
                            bitrate = combinedBitrate,
                            duration = duration,
                            fileSizeApproximate = estimateSizeBytes(duration, combinedBitrate)
                        )
                    } else {
                        // This is an audio-only variant, which we can ignore if we are properly
                        // pairing video variants with audio renditions.
                        null
                    }
                }
            }

            is HlsPlaylistParser.MediaPlaylist -> {
                // This logic for single media playlists remains the same and is correct.
                title = "HLS Stream"
                duration = (manifest.totalDuration * 1000).toLong()
                isLive = !manifest.hasEndList

                // Heuristic to guess height from URL if not available
                val inferredHeight =
                    manifest.baseUri.substringAfterLast('-').substringBefore('.').toIntOrNull()
                        ?: 480

                formats.add(
                    VideoFormatEntity(
                        formatId = "hls-media",
                        format = "hls-${inferredHeight}p",
                        formatNote = "${inferredHeight}p",
                        downloadStrategy = DownloadStrategy.HLS_MANIFEST.name,
                        ext = "mp4",
                        vcodec = "unknown",
                        acodec = "unknown",
                        url = manifest.baseUri,
                        manifestUrl = manifest.baseUri,
                        protocol = "m3u8_native",
                        httpHeaders = manifestHeaders,
                        manifestRequestUrl = credentialOriginUrl,
                        manifestRequestHeaders = resolvedRequestHeaders,
                        sourcePageUrl = sourcePageUrl,
                        height = inferredHeight,
                        width = 0,
                        duration = duration
                    )
                )
            }
        }

        if (formats.isEmpty()) {
            AppLogger.d("HLS Parse: No suitable video formats could be created.")
            return null
        }

        return VideoInfoWrapper(
            VideoInfo(
                title = title,
                originalUrl = manifest.baseUri,
                formats = VideFormatEntityList(formats.sortedByDescending { it.bitrate })
            ).apply {
                this.ext = "mp4"
                this.isRegularDownload = false
                this.duration = duration
                this.isLive = isLive
                this.isDetectedBySuperX = true
            }
        )
    }

    /**
     * Translates a parsed MPD Manifest into a VideoInfoWrapper object
     * containing a list of selectable video formats.
     */
    private fun parseMpdManifest(
        manifest: MpdPlaylistParser.MpdManifest,
        headers: Map<String, String>,
        requestHeaders: Map<String, String>,
        credentialOriginUrl: String,
        sourcePageUrl: String?
    ): VideoInfoWrapper? {
        val manifestHeaders = MediaRequestHeaderPolicy.ensureOriginHeader(
            headers,
            sourcePageUrl,
            manifest.baseUri
        )
        val resolvedRequestHeaders = MediaRequestHeaderPolicy.ensureOriginHeader(
            requestHeaders,
            sourcePageUrl,
            credentialOriginUrl
        )
        // 1. Detect if the stream is live. This is the primary indicator.
        val isLive = manifest.type == "dynamic"

        // 2. Determine duration. For live streams, duration is 0. For VoD, parse it.
        val durationInMillis = if (isLive) {
            0L
        } else {
            parseIso8601Duration(manifest.mediaPresentationDuration)
        }

        // 3. Find all video representations across all periods and adaptation sets.
        val allVideoRepresentations = manifest.periods.flatMap { it.adaptationSets }
            .filter { it.mimeType?.startsWith("video/") == true }
            .flatMap { it.representations }

        if (allVideoRepresentations.isEmpty()) {
            AppLogger.d("MPD Parse: No video representations found.")
            return null
        }

        val formats = allVideoRepresentations.mapNotNull { rep ->
            if (rep.height == 0 || rep.width == 0) return@mapNotNull null

            VideoFormatEntity(
                formatId = "mpd-${rep.height}p-${rep.bandwidth}",
                format = "mpd-${rep.height}p-${rep.bandwidth}",
                formatNote = "${rep.height}p",
                downloadStrategy = DownloadStrategy.DASH_MANIFEST.name,
                ext = "mp4",
                vcodec = MediaCodecClassifier.firstVideoCodec(rep.codecs) ?: "unknown",
                acodec = MediaCodecClassifier.firstAudioCodec(rep.codecs) ?: "unknown",
                url = manifest.baseUri, // The download URL is always the manifest URL
                manifestUrl = manifest.baseUri,
                protocol = "http_dash_segments",
                httpHeaders = manifestHeaders,
                manifestRequestUrl = credentialOriginUrl,
                manifestRequestHeaders = resolvedRequestHeaders,
                sourcePageUrl = sourcePageUrl,
                height = rep.height,
                width = rep.width,
                bitrate = rep.bandwidth,
                duration = durationInMillis,
                fileSizeApproximate = estimateSizeBytes(durationInMillis, rep.bandwidth)
            )
        }

        if (formats.isEmpty()) {
            AppLogger.d("MPD Parse: No suitable video representations found.")
            return null
        }

        return VideoInfoWrapper(
            VideoInfo(
                title = "MPEG-DASH Stream",
                originalUrl = manifest.baseUri,
                formats = VideFormatEntityList(formats.sortedByDescending { it.height })
            ).apply {
                this.ext = "mp4"
                this.isRegularDownload = false
                this.duration = durationInMillis
                this.isLive = isLive
                isDetectedBySuperX = true
            })
    }

    /**
     * Parses an ISO 8601 duration string into milliseconds.
     * Robustly handles standard formats and non-standard variants (e.g., PT6333.74S, PT1M90S).
     */
    private fun parseIso8601Duration(duration: String?): Long {
        if (duration.isNullOrBlank()) return 0L

        // 1. Try strict standard parsing first
        try {
            return Duration.parse(duration).toMillis()
        } catch (e: Exception) {
            // If strict parsing fails, use regex for a more flexible extraction
        }

        // Pattern matches: optional Hours (H), optional Minutes (M), and optional Seconds (S)
        // Groups: 1=Hours, 2=Minutes, 3=Seconds
        val pattern =
            Regex("PT(?:(\\d+(?:\\.\\d+)?)H)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?")

        return try {
            val matchResult = pattern.matchEntire(duration)
            if (matchResult != null) {
                val hours = matchResult.groupValues[1].ifEmpty { "0" }.toDouble()
                val minutes = matchResult.groupValues[2].ifEmpty { "0" }.toDouble()
                val seconds = matchResult.groupValues[3].ifEmpty { "0" }.toDouble()

                val totalSeconds = (hours * 3600) + (minutes * 60) + seconds
                (totalSeconds * 1000).toLong()
            } else {
                AppLogger.e("Unrecognized duration format: $duration")
                0L
            }
        } catch (e: Exception) {
            AppLogger.e("Error calculating duration for: $duration - ${e.message}")
            0L
        }
    }

    private fun estimateSizeBytes(durationMs: Long, bitrateBitsPerSecond: Long): Long {
        if (durationMs <= 0 || bitrateBitsPerSecond <= 0) {
            return 0L
        }

        return ((durationMs / 1000.0) * bitrateBitsPerSecond / 8.0).toLong()
    }


    /**
     * Helper function to fetch the first available media playlist from a master playlist.
     * This is used to accurately determine if the stream is live.
     */
    private fun fetchFirstMediaPlaylist(
        manifest: HlsPlaylistParser.MasterPlaylist,
        headers: Map<String, String>,
        credentialOriginUrl: String
    ): HlsPlaylistParser.MediaPlaylist? {
        // Find the first variant that has a valid URL.
        val firstVariantUrl = manifest.variants.firstOrNull()?.url ?: return null

        return try {
            ScopedHttpRequestExecutor.execute(
                client = client.getProxyOkHttpClient(),
                targetUrl = firstVariantUrl,
                headers = headers,
                credentialOriginUrl = credentialOriginUrl
            ).use { response ->
                val content = response.body.string()
                if (!response.isSuccessful || content.isEmpty()) {
                    return null
                }
                // Redirects can change the base URL used to resolve segments in the child playlist.
                HlsPlaylistParser.parse(content, response.request.url.toString())
                    as? HlsPlaylistParser.MediaPlaylist
            }
        } catch (e: Exception) {
            AppLogger.e(
                "Failed to fetch child media playlist " +
                    "host=${firstVariantUrl.toHttpUrlOrNull()?.host ?: "unknown"} " +
                    "error=${e.javaClass.simpleName}"
            )
            null
        }
    }
}
