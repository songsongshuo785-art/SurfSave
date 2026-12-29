package com.myAllVideoBrowser.util.downloaders.super_x_downloader

import android.content.Context
import android.text.format.Formatter
import android.util.Base64
import androidx.work.WorkerParameters
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.DiagnosticLogRedaction
import com.myAllVideoBrowser.util.downloaders.DownloadEngineKind
import com.myAllVideoBrowser.util.downloaders.DownloadPublication
import com.myAllVideoBrowser.util.downloaders.clearTaskDirectory
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.GenericDownloadWorkerWrapper
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.Progress
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.control.FileBasedDownloadController
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.HlsDownloader
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.HlsLiveDownloader
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.ManifestDownloader
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.MpdDownloader
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.MpdLiveDownloader
import com.myAllVideoBrowser.util.downloaders.taskDirectory
import com.myAllVideoBrowser.util.hls_parser.HlsPlaylistParser
import com.myAllVideoBrowser.util.hls_parser.MpdPlaylistParser
import com.myAllVideoBrowser.util.media.DownloadStrategy
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.collections.filter
import kotlin.collections.first
import kotlin.collections.flatMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient

class SuperXDownloaderWorker(appContext: Context, workerParams: WorkerParameters) :
    GenericDownloadWorkerWrapper(appContext, workerParams) {
    internal override val engine = DownloadEngineKind.SUPERX

    @Volatile
    private lateinit var taskId: String

    private val calls = ManifestExecutionCalls()

    override fun onWorkCancelled() = calls.cancel()

    override suspend fun handleAction(
        action: String, task: VideoTaskItem, headers: Map<String, String>, isFileRemove: Boolean
    ) {
        taskId = task.mId ?: requireNotNull(inputData.getString(GenericDownloader.Constants.TASK_ID_KEY))
        val directory = taskDirectory(fileUtil.tmpDir, taskId)
        val token = inputData.getString(GenericDownloader.Constants.EXECUTION_TOKEN_KEY).orEmpty()
        val controller = FileBasedDownloadController(directory)
        val mergeOnly = action == GenericDownloader.DownloaderActions.STOP_SAVE_ACTION
        try {
            when (action) {
                GenericDownloader.DownloaderActions.CANCEL -> {
                    val running = GenericDownloader.isWorkScheduled(applicationContext, taskId)
                    downloadQueueManager.withCanceledExecution(taskId, token, controller::requestCancel)
                    if (running) completeWork(Result.success())
                    else finishWork(task.also { it.taskState = VideoTaskState.CANCELED })
                    return
                }
                GenericDownloader.DownloaderActions.PAUSE -> {
                    downloadQueueManager.withPausedExecution(taskId, token, controller::requestPause)
                    completeWork(Result.success())
                    return
                }
                GenericDownloader.DownloaderActions.STOP_SAVE_ACTION -> {
                    if (GenericDownloader.isWorkScheduled(applicationContext, taskId)) {
                        downloadQueueManager.withActiveExecution(taskId, token, controller::requestStopAndSave)
                        completeWork(Result.success())
                        return
                    }
                }
                GenericDownloader.DownloaderActions.DOWNLOAD,
                GenericDownloader.DownloaderActions.RESUME -> Unit
                else -> throw IllegalArgumentException("Unsupported manifest download action")
            }
            if (execution?.checkpoint(status = VideoTaskState.PREPARE, live = mergeOnly, force = true) != true) {
                completeWork(Result.success())
                return
            }
            currentCoroutineContext().ensureActive()
            if (!downloadQueueManager.withActiveExecution(taskId, token, controller::start)) {
                completeWork(Result.success())
                return
            }
        } catch (error: IOException) {
            if (action == GenericDownloader.DownloaderActions.DOWNLOAD ||
                action == GenericDownloader.DownloaderActions.RESUME
            ) {
                initializationFailed(error)
                completeWork(Result.failure())
            } else {
                completeWork(Result.retry())
            }
            AppLogger.e("SuperX control failed error=${DiagnosticLogRedaction.errorType(error)}")
            return
        }

        // The directory and flag owner are fixed for the entire execution. Clearing the
        // flags again here would discard a pause/cancel accepted after withActiveExecution.
        if (!mergeOnly) {
            downloadTaskLogger.info(taskId, "SuperX download started")
            showProgress(task.also { it.mId = taskId }, Progress(0, 0))
        }
        val live = isLiveInput
        val hls = isHlsPlaylist()
        if (mergeOnly && !live || !hls && !isMpdPlaylist()) {
            finishWork(task.also {
                it.taskState = VideoTaskState.ERROR
                it.errorMessage = when {
                    mergeOnly && !live -> "Stop and save is only supported for live downloads."
                    mergeOnly -> "Unsupported live manifest type."
                    else -> "Unsupported manifest type."
                }
            })
            return
        }
        val requestHeaders = if (restoredPayload != null || mergeOnly) headers else decodeCookieHeader(headers)
        val label = (if (hls) "HLS" else "MPD") + (if (live) " Live" else "")
        val output = try {
            val downloader = strategy(hls, live, mergeOnly)
            downloader.download(task, requestHeaders, directory, controller) { progress ->
                onProgress(progress, task, isSizeEstimated = !live, isLive = live)
            }
        } catch (error: Exception) {
            // A system stop must preserve resumable files. Explicit user signals are handled
            // below only while this WorkManager execution is still active.
            currentCoroutineContext().ensureActive()
            when (controller.interruptionReason()) {
                FileBasedDownloadController.InterruptionReason.CANCEL -> task.taskState = VideoTaskState.CANCELED
                FileBasedDownloadController.InterruptionReason.PAUSE -> {
                    task.taskState = VideoTaskState.PAUSE
                    task.errorMessage = "Paused"
                }
                else -> {
                    if (error is CancellationException) throw error
                    AppLogger.e("$label download failed error=${DiagnosticLogRedaction.errorType(error)}")
                    task.taskState = VideoTaskState.ERROR
                    task.errorMessage = "$label download failed: ${error.message}"
                }
            }
            finishWork(task)
            return
        }
        currentCoroutineContext().ensureActive()
        finishWork(task.also {
            it.taskState = VideoTaskState.SUCCESS
            it.filePath = output.absolutePath
            it.totalSize = output.length()
            it.downloadSize = it.totalSize
            it.errorMessage = null
        })
    }

    private fun strategy(hls: Boolean, live: Boolean, mergeOnly: Boolean): ManifestDownloader {
        val client = proxyOkHttpClient.getProxyOkHttpClient().newBuilder().eventListener(calls).build()
        val merge: (Progress, VideoTaskItem) -> Unit = { progress, item ->
            if (hls && live) item.taskState = VideoTaskState.PREPARE
            onProgress(progress, item, isSizeEstimated = true, isLive = live, isOnMerge = true)
        }
        return when {
            hls && live -> HlsLiveDownloader(
                httpClient = client,
                getMediaPlaylists = { url, headers -> getMediaPlaylists(client, url, headers) },
                onMergeProgress = merge,
                videoCodec = selectedVideoCodec,
                mergeOnly = mergeOnly
            )
            live -> MpdLiveDownloader(
                httpClient = client,
                getMpdRepresentations = { url, headers -> getMpdRepresentations(client, url, headers) },
                onMergeProgress = merge,
                videoCodec = selectedVideoCodec,
                mergeOnly = mergeOnly
            )
            hls -> HlsDownloader(
                httpClient = client,
                getMediaSegments = { url, headers -> getMediaSegments(client, url, headers) },
                onMergeProgress = merge,
                threadCount = sharedPrefHelper.getM3u8DownloaderThreadCount(),
                videoCodec = selectedVideoCodec
            )
            else -> MpdDownloader(
                httpClient = client,
                getMpdRepresentations = { url, headers -> getMpdRepresentations(client, url, headers) },
                onMergeProgress = merge,
                threadCount = sharedPrefHelper.getM3u8DownloaderThreadCount(),
                videoCodec = selectedVideoCodec
            )
        }
    }

    @Throws(IOException::class)
    private fun getMediaPlaylists(
        client: OkHttpClient,
        playlistUrl: String, headers: Map<String, String>
    ): Pair<HlsPlaylistParser.MediaPlaylist?, HlsPlaylistParser.MediaPlaylist?> {
        fun fetchAndParse(url: String): HlsPlaylistParser.HlsPlaylist {
            return ScopedHttpRequestExecutor.execute(client, url, headers, playlistUrl).use { response ->
                val content = response.body.string()
                if (!response.isSuccessful || content.isEmpty()) {
                    throw IOException("Failed to download playlist at $url. HTTP ${response.code}")
                }
                HlsPlaylistParser.parse(content, response.request.url.toString())
            }
        }

        val selectedFormatId = selectedInputFormatId
            ?: throw IOException("No selected format ID was provided to the worker.")

        val initialPlaylist = fetchAndParse(playlistUrl)
        if (initialPlaylist !is HlsPlaylistParser.MasterPlaylist) {
            val mediaPlaylist = initialPlaylist as HlsPlaylistParser.MediaPlaylist
            return Pair(mediaPlaylist, null)
        }

        val selectedVideoVariant =
            initialPlaylist.variants.find { "hls-${it.height}p-${it.bandwidth}" == selectedFormatId }
        val selectedAudioRendition =
            initialPlaylist.alternateRenditions.find { it.type == HlsPlaylistParser.RenditionType.AUDIO && "hls-audio-${it.groupId}-${it.name}" == selectedFormatId }

        var videoPlaylist: HlsPlaylistParser.MediaPlaylist? = null
        var audioPlaylist: HlsPlaylistParser.MediaPlaylist? = null

        when {
            selectedVideoVariant != null -> {
                val videoMediaPlaylist = fetchAndParse(selectedVideoVariant.url)
                if (videoMediaPlaylist is HlsPlaylistParser.MediaPlaylist) {
                    videoPlaylist = videoMediaPlaylist
                } else {
                    throw IOException("Expected a media playlist from variant, but got another master playlist.")
                }

                val audioGroupId = selectedVideoVariant.audioGroupId
                if (audioGroupId != null) {
                    val audioRendition =
                        initialPlaylist.alternateRenditions.find { it.groupId == audioGroupId && it.type == HlsPlaylistParser.RenditionType.AUDIO && it.url != null }
                    if (audioRendition?.url != null) {
                        val audioMediaPlaylist = fetchAndParse(audioRendition.url)
                        if (audioMediaPlaylist is HlsPlaylistParser.MediaPlaylist) {
                            audioPlaylist = audioMediaPlaylist
                        }
                    }
                }
            }

            selectedAudioRendition?.url != null -> {
                val audioMediaPlaylist = fetchAndParse(selectedAudioRendition.url)
                if (audioMediaPlaylist is HlsPlaylistParser.MediaPlaylist) {
                    audioPlaylist = audioMediaPlaylist
                }
            }

            else -> throw IOException("The selected format ID '$selectedFormatId' could not be found in the HLS manifest.")
        }

        return Pair(videoPlaylist, audioPlaylist)
    }

    @Throws(IOException::class)
    private fun getMpdRepresentations(
        client: OkHttpClient,
        manifestUrl: String, headers: Map<String, String>
    ): Pair<MpdPlaylistParser.MpdRepresentation?, MpdPlaylistParser.MpdRepresentation?> {
        val manifest = ScopedHttpRequestExecutor.execute(
            client, manifestUrl, headers, manifestUrl
        ).use { response ->
            val content = response.body.string()
            if (!response.isSuccessful || content.isEmpty()) {
                throw IOException("Failed to download MPD manifest at $manifestUrl. HTTP ${response.code}")
            }
            MpdPlaylistParser.parse(content, response.request.url.toString())
        }

        val videoRepresentations =
            manifest.periods.first().adaptationSets.filter { it.mimeType?.startsWith("video/") == true }
                .flatMap { it.representations }

        val audioRepresentations =
            manifest.periods.first().adaptationSets.filter { it.mimeType?.startsWith("audio/") == true }
                .flatMap { it.representations }

        // 1. Get the selected format ID from the worker's input data.
        val selectedFormatId = selectedInputFormatId
        AppLogger.d("MPD: User selected format ID: $selectedFormatId")

        if (selectedFormatId == null) {
            throw IOException("No selected format ID was provided to the worker.")
        }

        // 2. Find the selected video/audio representation based on the ID.
        val selectedVideoRep = videoRepresentations.find {
            // Construct the ID on to match the detector's logic for video
            "mpd-${it.height}p-${it.bandwidth}" == selectedFormatId || "hls-${it.height}p-${it.bandwidth}" == selectedFormatId
        }

        val selectedAudioRep = audioRepresentations.find {
            // Construct the ID to match the detector's logic for audio
            "mpd-audio-${it.bandwidth}" == selectedFormatId || "hls-audio-${it.bandwidth}" == selectedFormatId
        }

        // 3. Determine the final video and audio representations to use.
        var finalVideoRep: MpdPlaylistParser.MpdRepresentation?
        var finalAudioRep: MpdPlaylistParser.MpdRepresentation?

        when {
            selectedVideoRep != null -> {
                // SCENARIO 1: A video format was selected.
                // Use the selected video and find the best corresponding audio.
                finalVideoRep = selectedVideoRep
                finalAudioRep =
                    audioRepresentations.maxByOrNull { it.bandwidth } // Always take the best audio
                AppLogger.d("MPD: Matched VIDEO format. Will use ${finalVideoRep.height}p and find best audio.")
            }

            selectedAudioRep != null -> {
                // SCENARIO 2: An audio format was selected.
                // We will only download the audio stream. Video will be null.
                finalVideoRep = null // Explicitly set video to null
                finalAudioRep = selectedAudioRep
                AppLogger.d("MPD: Matched AUDIO format. Preparing audio-only download.")
            }

            else -> {
                // SCENARIO 3: No match was found.
                // The provided format ID did not match any available representations.
                throw IOException("The selected format ID '$selectedFormatId' could not be found in the manifest.")
            }
        }

        AppLogger.d("MPD: Final Selected Video: ${finalVideoRep?.let { "${it.width}x${it.height}" } ?: "None"}")
        AppLogger.d("MPD: Final Selected Audio: ${finalAudioRep?.codecs ?: "None"}")

        return Pair(finalVideoRep, finalAudioRep)
    }

    @Throws(IOException::class)
    private fun getMediaSegments(
        client: OkHttpClient,
        playlistUrl: String, headers: Map<String, String>
    ): Pair<List<HlsPlaylistParser.MediaSegment>?, List<HlsPlaylistParser.MediaSegment>?> {
        fun fetchAndParse(url: String): HlsPlaylistParser.HlsPlaylist {
            return ScopedHttpRequestExecutor.execute(client, url, headers, playlistUrl).use { response ->
                val content = response.body.string()
                if (!response.isSuccessful || content.isEmpty()) {
                    throw IOException("Failed to download playlist at $url. HTTP ${response.code}")
                }
                HlsPlaylistParser.parse(content, response.request.url.toString())
            }
        }

        // 1. Get the selected format ID from the worker's input data.
        val selectedFormatId = selectedInputFormatId
        AppLogger.d("HLS: User selected format ID: $selectedFormatId")

        if (selectedFormatId == null) {
            throw IOException("No selected format ID was provided to the worker.")
        }

        val initialPlaylist = fetchAndParse(playlistUrl)
        if (initialPlaylist !is HlsPlaylistParser.MasterPlaylist) {
            val mediaPlaylist = initialPlaylist as HlsPlaylistParser.MediaPlaylist
            return Pair(mediaPlaylist.segments, null)
        }

        // 2. Find the selected video or audio variant from the Master Playlist.
        val selectedVideoVariant = initialPlaylist.variants.find { variant ->
            "hls-${variant.height}p-${variant.bandwidth}" == selectedFormatId
        }

        val selectedAudioRendition = initialPlaylist.alternateRenditions.find { rendition ->
            rendition.type == HlsPlaylistParser.RenditionType.AUDIO && "hls-audio-${rendition.groupId}-${rendition.name}" == selectedFormatId
        }
        var videoSegments: List<HlsPlaylistParser.MediaSegment>?
        var audioSegments: List<HlsPlaylistParser.MediaSegment>? = null

        // 3. Determine which segments to fetch based on the user's selection.
        when {
            selectedVideoVariant != null -> {
                // SCENARIO 1: User selected a video stream.
                AppLogger.d("HLS: Matched VIDEO format. Selecting variant host=${DiagnosticLogRedaction.host(selectedVideoVariant.url)}.")
                val videoMediaPlaylist = fetchAndParse(selectedVideoVariant.url)
                if (videoMediaPlaylist is HlsPlaylistParser.MediaPlaylist) {
                    videoSegments = videoMediaPlaylist.segments
                } else {
                    throw IOException("Expected a media playlist from variant, but got another master playlist.")
                }

                val audioGroupId = selectedVideoVariant.audioGroupId
                if (audioGroupId != null) {
                    val audioRendition = initialPlaylist.alternateRenditions.find {
                        it.groupId == audioGroupId && it.type == HlsPlaylistParser.RenditionType.AUDIO && it.url != null
                    }

                    if (audioRendition?.url != null) {
                        AppLogger.d("HLS: Found separate audio rendition at host: ${DiagnosticLogRedaction.host(audioRendition.url)}")
                        val audioMediaPlaylist = fetchAndParse(audioRendition.url)
                        if (audioMediaPlaylist is HlsPlaylistParser.MediaPlaylist) {
                            audioSegments = audioMediaPlaylist.segments
                        }
                    }
                }
            }

            selectedAudioRendition != null -> {
                // SCENARIO 2: User selected an audio-only stream.
                AppLogger.d("HLS: Matched AUDIO format. Preparing audio-only download from host: ${DiagnosticLogRedaction.host(selectedAudioRendition.url)}")
                videoSegments = null // No video to download
                if (selectedAudioRendition.url != null) {
                    val audioMediaPlaylist = fetchAndParse(selectedAudioRendition.url)
                    if (audioMediaPlaylist is HlsPlaylistParser.MediaPlaylist) {
                        audioSegments = audioMediaPlaylist.segments
                    }
                }
            }

            else -> {
                // SCENARIO 3: No match found.
                throw IOException("The selected format ID '$selectedFormatId' could not be found in the HLS manifest.")
            }
        }

        if (videoSegments.isNullOrEmpty() && audioSegments.isNullOrEmpty()) {
            throw IOException("Could not retrieve any media segments for the selected format.")
        }

        return Pair(videoSegments, audioSegments)
    }

    override fun finishWork(item: VideoTaskItem?) {
        if (!tryStartFinishing()) return

        val taskId = item?.mId ?: run {
            AppLogger.e("SuperX: Cannot finish work, taskId is NULL")
            completeWork(Result.failure())
            return
        }
        try {
            AppLogger.d("FFmpeg: Finishing work for task $taskId with state ${item.taskState}")

            if (item.taskState == VideoTaskState.CANCELED) {
                val token = inputData.getString(GenericDownloader.Constants.EXECUTION_TOKEN_KEY).orEmpty()
                downloadQueueManager.withCanceledExecution(taskId, token) {
                    if (!clearTaskDirectory(fileUtil.tmpDir, taskId)) {
                        downloadTaskLogger.warn(taskId, "Keeping unverified task directory")
                    }
                }
                completeWork(Result.success())
                return
            }
            val writer = execution
            if (writer == null || writer.id != taskId) {
                completeWork(Result.success())
                return
            }

            var published: DownloadPublication.Published? = null
            if (item.taskState == VideoTaskState.SUCCESS) {
                try {
                    val name = File(item.fileName.orEmpty()).name.ifBlank { "download.mp4" }
                    val target = fileUtil.uniqueMediaTarget(applicationContext, File(fileUtil.folderDir, name))
                    val source = File(requireNotNull(item.filePath) { "Missing download output" })
                    published = DownloadPublication(
                        applicationContext, fileUtil, downloadTaskLogger, "SuperX"
                    ).publish(writer, source, target, item.isLive)
                    if (published == null) {
                        completeWork(Result.success())
                        return
                    }
                    item.filePath = published.target.path
                    item.totalSize = published.size
                    item.downloadSize = published.size
                    item.errorMessage = null
                    item.lineInfo = "Success"
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    item.taskState = VideoTaskState.ERROR
                    item.errorMessage = error.message ?: "Media publication failed"
                }
            }
            val committed = commitTerminal(item, published)
            val failed = item.taskState == VideoTaskState.ERROR || item.taskState == VideoTaskState.ENOSPC
            completeWork(if (committed && failed) Result.failure() else Result.success())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            AppLogger.e("SuperX: Finishing task $taskId failed error=${DiagnosticLogRedaction.errorType(e)}")
            downloadTaskLogger.error(taskId, "SuperX download finish failed", e)
            completeWork(Result.failure())
        }
    }

    private fun showProgress(taskItem: VideoTaskItem, progress: Progress) {
        val isLive = isLiveInput

        if (isLive) {
            val downloadedDuration = taskItem.accumulatedDuration
            val hours = TimeUnit.SECONDS.toHours(downloadedDuration)
            val minutes = TimeUnit.SECONDS.toMinutes(downloadedDuration) % 60
            val seconds = downloadedDuration % 60

            val durationString = if (hours > 0) {
                String.format(Locale.ENGLISH, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.ENGLISH, "%02d:%02d", minutes, seconds)
            }

            taskItem.apply {
                // Format the notification line to show "Recording..." with size and duration.
                lineInfo = "Recording: ${
                    Formatter.formatShortFileSize(
                        applicationContext, progress.currentBytes
                    )
                } ($durationString)"
                taskState = VideoTaskState.DOWNLOADING
                totalSize = 0 // Total size is unknown
                downloadSize = progress.currentBytes
                percent = 99F // No percentage for live streams
            }

        } else {
            // --- Regular VOD Progress ---
            taskItem.apply {
                lineInfo = "Downloading: ${taskItem.fileName}"
                taskState = VideoTaskState.DOWNLOADING
                totalSize = progress.totalBytes
                downloadSize = progress.currentBytes
                percent = getPercentFromBytes(downloadSize, totalSize)
            }
        }
        val notificationData = notificationsHelper.createNotificationBuilder(taskItem)
        showLongRunningNotificationAsync(notificationData.first, notificationData.second)
    }

    private fun decodeCookieHeader(headers: Map<String, String>): Map<String, String> {
        return headers.toMutableMap().also { fixedHeaders ->
            fixedHeaders["Cookie"]?.let {
                try {
                    fixedHeaders["Cookie"] = String(Base64.decode(it, Base64.DEFAULT))
                } catch (e: IllegalArgumentException) {
                    AppLogger.e(
                        "SuperX: Failed to decode Cookie header error=${DiagnosticLogRedaction.errorType(e)}"
                    )
                }
            }
        }
    }

    private val isLiveInput get() = restoredPayload?.live
        ?: inputData.getBoolean(GenericDownloader.Constants.IS_LIVE, false)
    private val selectedVideoCodec get() = if (restoredPayload != null) {
        restoredPayload?.selection?.format()?.vcodec
    } else inputData.getString(GenericDownloader.Constants.VIDEO_CODEC)
    private val selectedInputFormatId get() = if (restoredPayload != null) {
        restoredPayload?.selection?.format()?.formatId
    } else inputData.getString(GenericDownloader.Constants.SELECTED_FORMAT_ID)

    private fun isHlsPlaylist(): Boolean {
        restoredPayload?.let { return it.selection?.strategy == DownloadStrategy.HLS_MANIFEST }
        return inputData.getBoolean(GenericDownloader.Constants.IS_M3U8, false)
    }

    private fun isMpdPlaylist(): Boolean {
        restoredPayload?.let { return it.selection?.strategy == DownloadStrategy.DASH_MANIFEST }
        return inputData.getBoolean(GenericDownloader.Constants.IS_MPD, false)
    }

    private fun onProgress(
        progress: Progress,
        task: VideoTaskItem,
        isSizeEstimated: Boolean,
        isLive: Boolean = false,
        isOnMerge: Boolean = false
    ) {
        if (getDone()) return
        val live = isLive || task.isLive
        if (!isOnMerge && !isSizeEstimated && !live) return
        val info = when {
            isOnMerge -> task.lineInfo.orEmpty()
            live -> "Live Recording"
            else -> "Downloading..."
        }
        val phase = if (isOnMerge) VideoTaskState.PREPARE else VideoTaskState.DOWNLOADING
        if (execution?.checkpoint(progress.currentBytes, progress.totalBytes, phase, info, live) == true) {
            showProgress(if (isOnMerge) task.clone() else task, progress)
        }
    }

    private fun finishWorkWithFailureTaskId(task: VideoTaskItem) {
        AppLogger.d("Cannot finish work because taskId is null")
        try {
            completeWork(Result.failure())
        } catch (e: Throwable) {
            AppLogger.e("SuperX: resume failure failed error=${DiagnosticLogRedaction.errorType(e)}")
        }
    }
}
