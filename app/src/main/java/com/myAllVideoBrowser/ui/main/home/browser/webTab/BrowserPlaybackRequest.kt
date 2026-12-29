package com.myAllVideoBrowser.ui.main.home.browser.webTab

import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.ui.main.player.PlaybackMediaIdentity
import com.myAllVideoBrowser.ui.main.player.PlaybackMediaKind
import com.myAllVideoBrowser.ui.main.player.PlaybackMediaKindResolver
import com.myAllVideoBrowser.util.media.MediaSelection
import org.json.JSONObject

internal class BrowserPlaybackRequest(
    val title: String,
    val mediaUrl: String,
    val playbackHeadersJson: String,
    val manifestEntryUrl: String,
    val manifestEntryHeadersJson: String,
    val mediaKind: PlaybackMediaKind,
    val formatId: String,
    val height: Int,
    /** 来源网页地址；SuperX 未记录来源页时为空，绝不拿清单地址冒充。 */
    val sourcePageUrl: String,
    val extractorInputUrl: String?,
    val mediaIdentity: String,
    val detectedBySuperX: Boolean,
    val extractedAt: Long,
    /** 业务层直播判定，来自 `VideoInfo.isLive`。 */
    val isLive: Boolean
) {
    companion object {
        fun create(
            video: VideoInfo,
            key: String,
            forceEmpty: Boolean,
            cookieFor: (String) -> String?
        ): BrowserPlaybackRequest? {
            val selection = MediaSelection.fromCandidate(video, key) ?: return null
            val url = selection.mediaUrl ?: return null
            val format = selection.format()
            val headers = selection.headers(cookieFor, forceEmpty)
            return BrowserPlaybackRequest(
                title = video.title,
                mediaUrl = url,
                playbackHeadersJson = JSONObject(headers.mediaHeaders).toString(),
                manifestEntryUrl = headers.manifestEntryUrl,
                manifestEntryHeadersJson = JSONObject(headers.manifestEntryHeaders).toString(),
                mediaKind = PlaybackMediaKindResolver.resolve(format),
                formatId = format.formatId.orEmpty(),
                height = format.height,
                sourcePageUrl = headers.sourcePageUrl,
                extractorInputUrl = selection.extractorInputUrl,
                mediaIdentity = PlaybackMediaIdentity.fromVideoInfo(video),
                detectedBySuperX = selection.isSuperX,
                extractedAt = System.currentTimeMillis(),
                isLive = video.isLive
            )
        }
    }
}
