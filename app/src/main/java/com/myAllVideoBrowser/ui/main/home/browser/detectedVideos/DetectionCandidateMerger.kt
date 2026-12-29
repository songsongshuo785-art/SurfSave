package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.VideoFormatUi
import com.myAllVideoBrowser.util.media.DownloadStrategy
import com.myAllVideoBrowser.util.media.DownloadStrategyResolver
import com.myAllVideoBrowser.util.media.MediaUrlIdentity
import kotlin.math.abs
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Candidate identity, stable order, format-local context and old selection keys. */
internal object DetectionCandidateMerger {
    fun mergeTelegramResolvedVideo(
        existing: VideoInfo,
        resolved: VideoInfo
    ): VideoInfo {
        return resolved.copy(
            id = existing.id,
            thumbnail = resolved.thumbnail.ifBlank { existing.thumbnail },
            duration = maxOf(existing.duration, resolved.duration)
        )
    }

    /**
     * True when an image candidate with the same URL identity is already known.
     * Used to skip the HEAD/Range probe on repeated scans of the same page.
     */
    fun isImageAlreadyDetected(existing: Collection<VideoInfo>, url: String): Boolean {
        val identity = normalizeMediaUrl(url)
        if (identity.isBlank()) return false

        return existing.any { info ->
            info.isImage && identity in mediaIdentityUrls(info)
        }
    }

    fun mediaIdentityUrls(info: VideoInfo): Set<String> {
        val formatUrls = info.formats.formats.flatMap {
            listOfNotNull(it.url, it.manifestUrl, it.videoOnlyUrl, it.audioOnlyUrl)
        }
        val downloadUrls = info.downloadUrls.map { it.url }
        return (formatUrls + downloadUrls)
            .map { normalizeMediaUrl(it) }
            .filter { it.isNotBlank() }
            .toSet()
    }

    fun normalizeMediaUrl(rawUrl: String?): String = MediaUrlIdentity.of(rawUrl)

    fun isVideoInfoDuplicate(existing: VideoInfo, newInfo: VideoInfo): Boolean {
        val existingUrls = mediaIdentityUrls(existing)
        val newUrls = mediaIdentityUrls(newInfo)
        if (existingUrls.isNotEmpty() && newUrls.isNotEmpty() && existingUrls.any { it in newUrls }) {
            return true
        }

        val existingPage = normalizeMediaUrl(existing.originalUrl)
        val newPage = normalizeMediaUrl(newInfo.originalUrl)
        val samePage = existingPage.isNotBlank() && existingPage == newPage
        val sameTitle = normalizeTitle(existing.title).isNotBlank() &&
            normalizeTitle(existing.title) == normalizeTitle(newInfo.title)
        val durationClose = durationsClose(existing, newInfo)

        return samePage && (sameTitle || durationClose)
    }

    fun merge(existing: VideoInfo, newInfo: VideoInfo): VideoInfo {
        // 身份必须按「该 format 自己的来源」计算：合并后的 VideoInfo 携带的是 VideoInfo 级标记，
        // 用它给 newInfo 的 format 算身份会把来源信息污染掉（进而把直链格式误判成其它策略）。
        // 相同选择键时保留先出现的顺序，但若后到候选带来同一来源页面上更完整的请求上下文
        // （例如补上了 Origin），则整组成组替换该 format 的请求上下文。
        val mergedByKey = linkedMapOf<String, VideoFormatEntity>()
        existing.formats.formats.forEach { candidate ->
            val format = localFormat(existing, candidate)
            val key = VideoFormatUi.selectionKey(existing, format)
            if (!mergedByKey.containsKey(key)) {
                mergedByKey[key] = format
            }
        }
        newInfo.formats.formats.forEach { candidate ->
            val format = localFormat(newInfo, candidate)
            val key = VideoFormatUi.selectionKey(newInfo, format)
            val current = mergedByKey[key]
            if (current == null) {
                mergedByKey[key] = format
            } else {
                val merged = DetectionRequestContextPolicy.chooseFormatContext(current, format)
                if (merged !== current) {
                    AppLogger.d(
                        "DETECTION_MERGE: context_updated mediaHost=${formatMediaHost(merged)} " +
                            "headers=${DetectionRequestContextPolicy.formatHeaderNames(merged)}"
                    )
                    mergedByKey[key] = merged
                } else {
                    AppLogger.d(
                        "DETECTION_MERGE: kept_existing mediaHost=${formatMediaHost(current)} " +
                            "headers=${DetectionRequestContextPolicy.formatHeaderNames(current)}"
                    )
                }
            }
        }

        return existing.copy(
            title = existing.title.ifBlank { newInfo.title },
            ext = existing.ext.ifBlank { newInfo.ext },
            thumbnail = existing.thumbnail.ifBlank { newInfo.thumbnail },
            duration = maxOf(existing.duration, newInfo.duration),
            originalUrl = existing.originalUrl.ifBlank { newInfo.originalUrl },
            downloadUrls = (existing.downloadUrls + newInfo.downloadUrls)
                .distinctBy { normalizeMediaUrl(it.url) },
            formats = VideFormatEntityList(mergedByKey.values.toList()),
            // legacy compatibility mirror，仅用于展示/旧逻辑读取；路由权威是 DownloadEngineKindResolver。
            isRegularDownload = existing.isRegularDownload && newInfo.isRegularDownload,
            isLive = existing.isLive || newInfo.isLive,
            isDetectedBySuperX = existing.isDetectedBySuperX || newInfo.isDetectedBySuperX
        )
    }

    private fun formatMediaHost(format: VideoFormatEntity): String {
        return format.manifestUrl?.toHttpUrlOrNull()?.host
            ?: format.url?.toHttpUrlOrNull()?.host
            ?: "unknown"
    }

    fun videoLogSummary(videoInfo: VideoInfo): String {
        val hosts = videoInfo.formats.formats
            .map { formatMediaHost(it) }
            .filter { it != "unknown" }
            .distinct()
            .take(3)
            .joinToString(",")
            .ifBlank { "unknown" }
        return "id=${videoInfo.id} formats=${videoInfo.formats.formats.size} " +
            "isM3u8=${videoInfo.isM3u8} hosts=$hosts"
    }

    /**
     * 选择键迁移：**保持用户原来实际选中的那条 format**，只把旧 key 升级成新身份；
     * 只有旧 key 完全解析不到任何 format 时才退回到默认最优。
     *
     * 不得写成「重新跑一遍 best selection」——那会在 merge 进来一条 1080p 后
     * 把用户刚刚手动选的 720p 自动改掉。
     */
    fun reselectKey(info: VideoInfo, oldKey: String?): String? {
        if (oldKey != null) {
            val preserved = VideoFormatUi.findFormat(info, oldKey)
            if (preserved != null) {
                return VideoFormatUi.selectionKey(info, preserved)
            }
        }
        return VideoFormatUi.defaultSelectionKey(info)
    }

    private fun normalizeTitle(title: String): String {
        return title.lowercase()
            .replace(Regex("""\.[a-z0-9]{2,5}$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun durationsClose(existing: VideoInfo, newInfo: VideoInfo): Boolean {
        val existingDuration = detectedDurationMs(existing)
        val newDuration = detectedDurationMs(newInfo)
        if (existingDuration <= 0 || newDuration <= 0) {
            return false
        }

        return abs(existingDuration - newDuration) <= 2_000L
    }

    fun detectedDurationMs(info: VideoInfo): Long {
        val formatDuration = info.formats.formats.mapNotNull { it.duration }.maxOrNull() ?: 0L
        return maxOf(info.duration, formatDuration)
    }

    // A legacy direct format has no local strategy. Pin it before the video-level AND
    // loses the old flag when merging with an extractor or manifest.
    private fun localFormat(video: VideoInfo, format: VideoFormatEntity): VideoFormatEntity {
        if (!video.isRegularDownload || DownloadStrategyResolver.hasValidExplicitStrategy(format)) {
            return format
        }
        return format.copy(
            downloadStrategy = DownloadStrategy.DIRECT_HTTP.name,
            sourcePageUrl = format.sourcePageUrl ?: video.originalUrl.takeIf(String::isNotBlank),
            url = format.url?.takeIf(String::isNotBlank) ?: video.firstUrlToString.takeIf(String::isNotBlank)
        )
    }
}
