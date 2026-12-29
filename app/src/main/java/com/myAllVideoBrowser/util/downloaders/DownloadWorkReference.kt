package com.myAllVideoBrowser.util.downloaders

import androidx.work.Data
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.Constants
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.DownloaderActions
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.SuperXDownloadSourceResolver
import com.myAllVideoBrowser.util.media.MediaSelection

/** Execution arguments exist only in memory. The selected format lives in Room. */
internal class DownloadWorkPayload(
    val title: String,
    val fileName: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val selection: MediaSelection? = null,
    val duration: Long = 0,
    val live: Boolean = false
)

internal object DownloadWorkReference {
    private const val VERSION = "DOWNLOAD_INPUT_VERSION"
    private const val CURRENT = 1
    const val EXECUTION_TAG_PREFIX = "download-execution:"

    fun executionTag(token: String): String = EXECUTION_TAG_PREFIX + token

    fun usesRoom(input: Data): Boolean {
        if (VERSION !in input.keyValueMap) return false
        require(input.getInt(VERSION, 0) == CURRENT) { "Unsupported download input version" }
        return true
    }

    fun create(id: String, token: String): Data.Builder {
        require(id.isNotBlank()) { "Missing task ID" }
        return Data.Builder()
            .putInt(VERSION, CURRENT)
            .putString(Constants.TASK_ID_KEY, id)
            .putString(Constants.EXECUTION_TOKEN_KEY, token)
    }

    fun control(task: ProgressInfo, action: String): Data.Builder {
        val builder = create(task.id, task.executionToken)
        // Cancellation can finish after the queue removed its row. Only the local name is needed.
        if (action == DownloaderActions.CANCEL) builder.putString(Constants.FILENAME_KEY, task.videoInfo.name)
        return builder.putString(Constants.ACTION_KEY, action)
    }

    fun restore(input: Data, current: ProgressInfo?, engine: DownloadEngineKind): DownloadWorkPayload? {
        require(usesRoom(input))
        val id = requireNotNull(input.getString(Constants.TASK_ID_KEY)?.takeIf(String::isNotBlank))
        val token = requireNotNull(input.getString(Constants.EXECUTION_TOKEN_KEY))
        val action = input.getString(Constants.ACTION_KEY)
        if (current == null) {
            if (action != DownloaderActions.CANCEL || engine == DownloadEngineKind.YTDLP) return null
            return DownloadWorkPayload("", requireNotNull(input.getString(Constants.FILENAME_KEY)), "")
        }
        if (current.id != id || current.executionToken != token) return null
        val video = current.videoInfo
        if (DownloadEngineKindResolver.kindOf(current) != engine) return null
        if (action == DownloaderActions.DOWNLOAD || action == DownloaderActions.RESUME) {
            if (!isActive(current)) return null
            return resolve(video, engine)
        }
        if (action == DownloaderActions.STOP_SAVE_ACTION && engine == DownloadEngineKind.SUPERX) {
            return resolve(video, engine)
        }
        require(action == DownloaderActions.PAUSE || action == DownloaderActions.CANCEL ||
            action == DownloaderActions.STOP_SAVE_ACTION || action == DownloaderActions.RECOVER_FINALIZATION)
        return DownloadWorkPayload(video.title, video.name, "")
    }

    fun resolve(video: VideoInfo, engine: DownloadEngineKind): DownloadWorkPayload {
        val selected = SelectedFormatSelector.restore(video, engine)
        val url: String
        val headers: Map<String, String>
        when (engine) {
            DownloadEngineKind.SUPERX -> {
                val source = SuperXDownloadSourceResolver.resolve(selected)
                url = source.url
                headers = source.headers
            }
            DownloadEngineKind.REGULAR -> {
                url = requireNotNull(selected.mediaUrl) { "Missing selected direct URL" }
                headers = selected.headers().mediaHeaders
            }
            DownloadEngineKind.YTDLP -> {
                url = requireNotNull(selected.extractorInputUrl?.takeIf(String::isNotBlank)) {
                    "Missing selected extractor input"
                }
                headers = emptyMap()
            }
        }
        require(url.isNotBlank()) { "Missing selected URL" }
        return DownloadWorkPayload(
            video.title, video.name, url, headers, selected, video.duration, video.isLive
        )
    }

    fun isActive(task: ProgressInfo): Boolean =
        task.executionToken.isNotBlank() && task.downloadStatus in activeStates

    private val activeStates = setOf(
        VideoTaskState.PREPARE, VideoTaskState.START, VideoTaskState.DOWNLOADING, VideoTaskState.PROXYREADY
    )
}
