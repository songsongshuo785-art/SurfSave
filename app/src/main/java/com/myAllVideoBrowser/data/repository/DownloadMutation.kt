package com.myAllVideoBrowser.data.repository

import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState

/** Values are copied from the callback. Mutable ProgressInfo never escapes a read. */
data class DownloadCheckpoint(
    val downloaded: Long,
    val total: Long,
    val fragments: Int,
    val fragmentCount: Int,
    val live: Boolean,
    val status: Int,
    val info: String
) {
    init {
        require(status == VideoTaskState.DOWNLOADING || status == VideoTaskState.PREPARE)
    }
}

/** A null expected state means any *active* state with no outstanding control intent. */
data class DownloadTransition(
    val expected: Int?,
    val status: Int,
    val info: String,
    val later: Boolean = false,
    val finalUri: String = "",
    val finalSize: Long = 0,
    val completedAt: Long = when (status) {
        VideoTaskState.PAUSE, VideoTaskState.PENDING -> 0L
        else -> System.currentTimeMillis()
    }
) {
    init {
        require(status in setOf(
            VideoTaskState.PAUSE, VideoTaskState.PENDING, VideoTaskState.CANCELED,
            VideoTaskState.SUCCESS, VideoTaskState.ERROR, VideoTaskState.ENOSPC
        ))
        if (status == VideoTaskState.SUCCESS) {
            require(expected == VideoTaskState.FINALIZING && finalUri.isNotBlank() && finalSize > 0)
        } else {
            require(finalUri.isEmpty() && finalSize == 0L)
        }
    }
}
