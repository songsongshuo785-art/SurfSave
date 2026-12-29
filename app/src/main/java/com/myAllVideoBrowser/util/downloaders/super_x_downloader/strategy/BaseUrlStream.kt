package com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy

import com.myAllVideoBrowser.util.downloaders.custom_downloader.CustomFileDownloader
import com.myAllVideoBrowser.util.downloaders.custom_downloader.DashRangeResume
import com.myAllVideoBrowser.util.downloaders.custom_downloader.DownloadListener
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.WorkerExecution
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.control.FileBasedDownloadController
import java.io.File
import java.io.IOException
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

internal enum class DashBaseUrlTrack(val directory: String, val media: String) {
    VIDEO("dash_video_v1", DashRangeResume.VIDEO_FILE),
    AUDIO("dash_audio_v1", DashRangeResume.AUDIO_FILE);

    fun output(root: File): File {
        val task = root.canonicalFile
        val store = File(task, directory)
        if (!task.isDirectory || store.canonicalFile != store ||
            (!store.isDirectory && !store.mkdir() && !store.isDirectory)
        ) throw IOException("Cannot prepare DASH range directory")
        val target = File(store, media)
        if (target.canonicalFile != target || store.listFiles()?.all { it.canonicalFile == it } != true) {
            throw IOException("Invalid DASH range directory")
        }
        return target
    }
}

/** One DASH BaseURL transfer. Its monitor is a child that always ends with this transfer. */
internal suspend fun downloadBaseUrlStream(
    client: OkHttpClient,
    threadCount: Int,
    url: String,
    directory: File,
    track: DashBaseUrlTrack,
    headers: Map<String, String>,
    credentialOriginUrl: String,
    controller: FileBasedDownloadController,
    onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
): File = coroutineScope {
    if (controller.isInterrupted()) throw CancellationException("Download interrupted.")
    val outputFile = track.output(directory)
    val legacy = File(directory.canonicalFile, track.media)
    val transfer = WorkerExecution<Result<Unit>>()
    val listener = object : DownloadListener {
        override fun onSuccess() {
            transfer.complete(Result.success(Unit))
        }

        override fun onFailure(e: Throwable) {
            transfer.complete(Result.failure(e))
        }

        override fun onProgressUpdate(downloadedBytes: Long, totalBytes: Long) {
            if (!transfer.finishing) onProgress(downloadedBytes, totalBytes)
        }

        override fun onChunkProgressUpdate(downloadedBytes: Long, allBytesChunk: Long, chunkIndex: Int) = Unit
        override fun onChunkFailure(e: Throwable, index: CustomFileDownloader.Chunk) = Unit
    }
    val downloader = CustomFileDownloader(
        URL(url), outputFile, threadCount, headers, client, listener, false,
        credentialOriginUrl = credentialOriginUrl, controlsPrepared = true, dashLegacyFile = legacy
    )
    val monitor = launch {
        while (isActive && !transfer.finishing) {
            delay(500)
            if (controller.isInterrupted()) {
                downloader.interruptForSystemStop()
                return@launch
            }
        }
    }
    val outcome = transfer.run(
        onCancel = downloader::interruptForSystemStop,
        release = { monitor.cancel() }
    ) {
        if (controller.isInterrupted()) throw CancellationException("Download interrupted.")
        downloader.download()
    }
    if (controller.isInterrupted()) throw CancellationException("Download interrupted.")
    outcome.getOrThrow()
    outputFile
}
