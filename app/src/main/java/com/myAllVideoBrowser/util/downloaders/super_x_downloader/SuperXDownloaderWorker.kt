package com.myAllVideoBrowser.util.downloaders.super_x_downloader

import android.content.Context
import android.text.format.Formatter
import android.util.Base64
import androidx.core.net.toUri
import androidx.work.WorkerParameters
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.DiagnosticLogRedaction
import com.myAllVideoBrowser.util.DownloadedMediaValidator
import com.myAllVideoBrowser.util.ErrorLogRecorder
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.downloaders.DownloadEngineKind
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.GenericDownloadWorkerWrapper
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.Progress
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.control.FileBasedDownloadController
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.HlsDownloader
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.HlsLiveDownloader
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.MpdDownloader
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.MpdLiveDownloader
import com.myAllVideoBrowser.util.hls_parser.HlsPlaylistParser
import com.myAllVideoBrowser.util.hls_parser.MpdPlaylistParser
import com.myAllVideoBrowser.util.media.DownloadStrategy
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.collections.filter
import kotlin.collections.first
import kotlin.collections.flatMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class SuperXDownloaderWorker(appContext: Context, workerParams: WorkerParameters) :
    GenericDownloadWorkerWrapper(appContext, workerParams) {
    internal override val engine = DownloadEngineKind.SUPERX


    @Volatile
    private lateinit var taskId: String
    private val workerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activeControllers = CopyOnWriteArrayList<FileBasedDownloadController>()

    override fun handleAction(
        action: String, task: VideoTaskItem, headers: Map<String, String>, isFileRemove: Boolean
    ) {
        taskId = task.mId ?: inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)!!
        val downloadDir = fileUtil.tmpDir.resolve(taskId)

        val controller = FileBasedDownloadController(downloadDir)
        activeControllers.add(controller)

        try {
            when (action) {
                GenericDownloader.DownloaderActions.DOWNLOAD, GenericDownloader.DownloaderActions.RESUME -> {
                    controller.start()
                    startDownload(task, headers)
                }

                GenericDownloader.DownloaderActions.CANCEL -> {
                    AppLogger.d("HLS: Cancel action received for task $taskId. Creating flag file.")
                    val isWorkerRunning =
                        GenericDownloader.isWorkScheduled(applicationContext, taskId)
                    if (isWorkerRunning) {
                        controller.requestCancel()
                        completeWork(Result.success())
                    } else {
                        controller.requestCancel()
                        finishWork(task.also { it.taskState = VideoTaskState.CANCELED })
                    }
                }

                GenericDownloader.DownloaderActions.PAUSE -> {
                    AppLogger.d("HLS: Pause action received for task $taskId. Creating flag file.")
                    controller.requestPause()
                    completeWork(Result.success())
                }

                GenericDownloader.DownloaderActions.STOP_SAVE_ACTION -> {
                    AppLogger.d("HLS (Live): Stop and Save action received for task $taskId.")
                    val isWorkerRunning =
                        GenericDownloader.isWorkScheduled(applicationContext, taskId)

                    if (isWorkerRunning) {
                        AppLogger.d("HLS (Live): Worker is active. Signaling it to stop and save.")
                        controller.requestStopAndSave()
                        completeWork(Result.success()) // Acknowledge the request
                    } else {
                        AppLogger.d("SuperX (Live): No active worker found. Starting a merge-only job.")
                        when {
                            !isLiveInput -> {
                                finishWork(task.also {
                                    it.taskState = VideoTaskState.ERROR
                                    it.errorMessage = "Stop and save is only supported for live downloads."
                                })
                            }
                            isHlsPlaylist() -> startLiveHlsDownloadLoop(
                                task,
                                headers,
                                mergeOnly = true
                            )
                            isMpdPlaylist() -> startMpdLiveDownload(
                                task,
                                headers,
                                mergeOnly = true
                            )
                            else -> finishWork(task.also {
                                it.taskState = VideoTaskState.ERROR
                                it.errorMessage = "Unsupported live manifest type."
                            })
                        }
                    }
                }
            }
        } catch (e: IOException) {
            finishWorkWithFailureTaskId(task)
            AppLogger.e("SuperX: Failed to create state flag file error=${DiagnosticLogRedaction.errorType(e)}")
        }
    }


    private fun startDownload(task: VideoTaskItem, headersRaw: Map<String, String>) {
        val taskDuration = restoredPayload?.duration ?: inputData.getLong(GenericDownloader.Constants.DURATION, 0)
        AppLogger.d("Custom M3U8/MPD: Starting download for initial taskId: $taskId with duration: $taskDuration")
        downloadTaskLogger.info(taskId, "SuperX download started: ${task.fileName}")

        val headers = if (restoredPayload != null) headersRaw else decodeCookieHeader(headersRaw)

        val isLive = isLiveInput

        // 先前台化，再联网解析 manifest：后台配额/进程回收不会在 manifest 请求阶段把任务掐掉。
        showProgress(task.also { it.mId = taskId }, Progress(0, 0))

        // Check if the URL is a playlist
        if (isHlsPlaylist()) {
            AppLogger.d("HLS Playlist detected. Starting advanced parsing flow.")
            if (isLive) {
                startLiveHlsDownloadLoop(task, headers)
            } else {
                startHlsDownload(task, headers)
            }
        } else if (isMpdPlaylist()) {
            AppLogger.d("MPD Manifest detected. Starting advanced parsing flow.")
            if (isLive) {
                startMpdLiveDownload(task, headers)
            } else {
                startMpdDownload(task, headers)
            }
        } else {
            val tsk = task.apply {
                this.taskState = VideoTaskState.ERROR
                this.errorMessage = "Unsupported manifest type."
            }
            finishWork(tsk)
        }
    }

    private fun startLiveHlsDownloadLoop(
        task: VideoTaskItem,
        headers: Map<String, String>,
        mergeOnly: Boolean = false
    ) {
        AppLogger.d("HLS (Live): Delegating download for task $taskId to HlsLiveDownloader strategy.")
        val hlsTmpDir = fileUtil.tmpDir.resolve(taskId)
        val controller = FileBasedDownloadController(hlsTmpDir)
        activeControllers.add(controller)
        controller.start()

        workerScope.launch {
            try {
                val httpClient = proxyOkHttpClient.getProxyOkHttpClient()
                // 1. Instantiate the HlsLiveDownloader strategy
                val liveDownloader = HlsLiveDownloader(
                    httpClient = httpClient,
                    getMediaPlaylists = { url, requestHeaders ->
                        getMediaPlaylists(httpClient, url, requestHeaders)
                    },
                    onMergeProgress = { progress, progressTask ->
                        onProgress(
                            progress,
                            progressTask.also {
                                it.taskState = VideoTaskState.PREPARE
                            },
                            isSizeEstimated = true,
                            isLIve = true,
                            isOnMerge = true
                        )
                    },
                    videoCodec = selectedVideoCodec,
                    mergeOnly = mergeOnly
                )

                // 2. Execute the download. This handles the entire live recording loop.
                val finalOutputFile = liveDownloader.download(
                    task = task,
                    headers = headers,
                    downloadDir = hlsTmpDir,
                    controller = controller,
                    onProgress = { progress ->
                        onProgress(progress, task, isSizeEstimated = false, isLIve = true)
                    }
                )

                // 3. Handle success
                AppLogger.d("HLS (Live): Strategy download completed successfully.")
                val completedTask = task.also {
                    it.taskState = VideoTaskState.SUCCESS
                    it.filePath = finalOutputFile.absolutePath
                    it.totalSize = finalOutputFile.length()
                    it.downloadSize = it.totalSize
                    it.errorMessage = null
                }
                finishWork(completedTask)

            } catch (e: Exception) {
                // 4. Handle failures (Pause, Cancel, Error)
                val interruptionReason = controller.interruptionReason()
                if (e is CancellationException &&
                    interruptionReason != FileBasedDownloadController.InterruptionReason.PAUSE &&
                    interruptionReason != FileBasedDownloadController.InterruptionReason.CANCEL
                ) {
                    throw e
                }
                when (interruptionReason) {
                    FileBasedDownloadController.InterruptionReason.CANCEL -> {
                        AppLogger.d("HLS (Live): Task $taskId was canceled.")
                        finishWork(task.apply { taskState = VideoTaskState.CANCELED })
                        return@launch
                    }

                    FileBasedDownloadController.InterruptionReason.PAUSE -> {
                        AppLogger.d("HLS (Live): Task $taskId is pausing gracefully.")
                        finishWork(task.also {
                            it.taskState = VideoTaskState.PAUSE
                            it.errorMessage = "Paused"
                        })
                    }

                    FileBasedDownloadController.InterruptionReason.NONE,
                    FileBasedDownloadController.InterruptionReason.STOP_AND_SAVE -> {
                        AppLogger.e("HLS (Live): Download failed for task $taskId: error=${DiagnosticLogRedaction.errorType(e)}")
                        finishWork(task.also {
                            it.taskState = VideoTaskState.ERROR
                            it.errorMessage = "HLS Live download failed: ${e.message}"
                        })
                    }
                }
            }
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

    private fun startMpdDownload(task: VideoTaskItem, headers: Map<String, String>) {
        AppLogger.d("MPD: Delegating download for task $taskId to MpdDownloader strategy.")
        val mpdTmpDir = fileUtil.tmpDir.resolve(taskId)
        val controller = FileBasedDownloadController(mpdTmpDir)
        activeControllers.add(controller)
        controller.start()

        workerScope.launch {
            try {
                val httpClient = proxyOkHttpClient.getProxyOkHttpClient()
                // 1. Instantiate the MpdDownloader strategy
                val mpdDownloader = MpdDownloader(
                    httpClient = httpClient,
                    getMpdRepresentations = { url, requestHeaders ->
                        getMpdRepresentations(httpClient, url, requestHeaders)
                    },
                    onMergeProgress = { progress, progressTask ->
                        onProgress(
                            progress,
                            progressTask,
                            isSizeEstimated = true,
                            isOnMerge = true
                        )
                    },
                    threadCount = sharedPrefHelper.getM3u8DownloaderThreadCount(),
                    videoCodec = selectedVideoCodec
                )

                // 2. Execute the download. This one method handles both segment and BaseURL logic.
                val finalOutputFile = mpdDownloader.download(
                    task = task,
                    headers = headers,
                    downloadDir = mpdTmpDir,
                    controller = controller,
                    onProgress = { progress ->
                        onProgress(progress, task, isSizeEstimated = true)
                    }
                )

                // 3. Handle success
                AppLogger.d("MPD: Strategy download completed successfully.")
                val completedTask = task.also {
                    it.taskState = VideoTaskState.SUCCESS
                    it.filePath = finalOutputFile.absolutePath
                    it.totalSize = finalOutputFile.length()
                    it.downloadSize = it.totalSize
                    it.errorMessage = null
                }
                finishWork(completedTask)

            } catch (e: Exception) {
                // 4. Handle failures
                if (e is CancellationException &&
                    controller.interruptionReason() == FileBasedDownloadController.InterruptionReason.NONE
                ) {
                    return@launch
                }
                when {
                    controller.isCancelRequested() -> {
                        AppLogger.d("MPD: Task $taskId was canceled by user.")
                        finishWork(task.also { it.taskState = VideoTaskState.CANCELED })
                        return@launch
                    }

                    controller.isPauseRequested() || e is CancellationException -> {
                        AppLogger.d("MPD: Task $taskId is pausing gracefully.")
                        finishWork(task.also {
                            it.taskState = VideoTaskState.PAUSE
                            it.errorMessage = "Paused"
                        })
                    }

                    else -> {
                        AppLogger.e("MPD: Download failed for task $taskId: error=${DiagnosticLogRedaction.errorType(e)}")
                        finishWork(task.also {
                            it.taskState = VideoTaskState.ERROR
                            it.errorMessage = "MPD download failed: ${e.message}"
                        })
                    }
                }
            }
        }
    }

    private fun startMpdLiveDownload(
        task: VideoTaskItem,
        headers: Map<String, String>,
        mergeOnly: Boolean = false
    ) {
        AppLogger.d("MPD (Live): Delegating download for task $taskId to MpdLiveDownloader strategy.")
        val mpdTmpDir = fileUtil.tmpDir.resolve(taskId)
        val controller = FileBasedDownloadController(mpdTmpDir)
        activeControllers.add(controller)
        controller.start()

        workerScope.launch {
            try {
                val httpClient = proxyOkHttpClient.getProxyOkHttpClient()
                // 1. Instantiate the MpdLiveDownloader strategy
                val liveDownloader = MpdLiveDownloader(
                    httpClient = httpClient,
                    getMpdRepresentations = { url, requestHeaders ->
                        getMpdRepresentations(httpClient, url, requestHeaders)
                    },
                    onMergeProgress = { progress, progressTask ->
                        onProgress(
                            progress,
                            progressTask,
                            isSizeEstimated = true,
                            isLIve = true,
                            isOnMerge = true
                        )
                    },
                    videoCodec = selectedVideoCodec,
                    mergeOnly = mergeOnly
                )

                // 2. Execute the download. This handles the entire live recording loop.
                val finalOutputFile = liveDownloader.download(
                    task = task,
                    headers = headers,
                    downloadDir = mpdTmpDir,
                    controller = controller,
                    onProgress = { progress ->
                        onProgress(progress, task, isSizeEstimated = false, isLIve = true)
                    }
                )

                // 3. Handle success
                AppLogger.d("MPD (Live): Strategy download completed successfully.")
                val completedTask = task.also {
                    it.taskState = VideoTaskState.SUCCESS
                    it.filePath = finalOutputFile.absolutePath
                    it.totalSize = finalOutputFile.length()
                    it.downloadSize = it.totalSize
                    it.errorMessage = null
                }
                finishWork(completedTask)

            } catch (e: Exception) {
                // 4. Handle failures without promoting an interrupted partial file to success.
                val interruptionReason = controller.interruptionReason()
                if (e is CancellationException &&
                    interruptionReason != FileBasedDownloadController.InterruptionReason.PAUSE &&
                    interruptionReason != FileBasedDownloadController.InterruptionReason.CANCEL
                ) {
                    throw e
                }
                when (interruptionReason) {
                    FileBasedDownloadController.InterruptionReason.CANCEL -> {
                        AppLogger.d("MPD (Live): Task $taskId was canceled by user.")
                        finishWork(task.apply { taskState = VideoTaskState.CANCELED })
                        return@launch
                    }
                    FileBasedDownloadController.InterruptionReason.PAUSE -> {
                        AppLogger.d("MPD (Live): Task $taskId was paused by user.")
                        finishWork(task.also {
                            it.taskState = VideoTaskState.PAUSE
                            it.errorMessage = "Paused"
                        })
                    }
                    FileBasedDownloadController.InterruptionReason.NONE,
                    FileBasedDownloadController.InterruptionReason.STOP_AND_SAVE -> {
                        AppLogger.e("MPD (Live): Download failed for task $taskId: error=${DiagnosticLogRedaction.errorType(e)}")
                        finishWork(task.also {
                            it.taskState = VideoTaskState.ERROR
                            it.errorMessage = "MPD Live download failed: ${e.message}"
                        })
                    }
                }
            }
        }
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

    private fun startHlsDownload(task: VideoTaskItem, headers: Map<String, String>) {
        AppLogger.d("HLS: Delegating download for task $taskId to HlsDownloader strategy.")
        val hlsTmpDir = fileUtil.tmpDir.resolve(taskId)
        val controller = FileBasedDownloadController(hlsTmpDir)
        activeControllers.add(controller)
        controller.start()

        // The worker's main coroutine scope will manage the lifecycle of the download.
        workerScope.launch {
            try {
                val httpClient = proxyOkHttpClient.getProxyOkHttpClient()
                // 1. Instantiate the HlsDownloader strategy with its dependencies.
                val hlsDownloader = HlsDownloader(
                    httpClient = httpClient,
                    getMediaSegments = { url, requestHeaders ->
                        getMediaSegments(httpClient, url, requestHeaders)
                    },
                    onMergeProgress = { progress, progressTask ->
                        onProgress(
                            progress,
                            progressTask,
                            isSizeEstimated = true,
                            isOnMerge = true
                        )
                    },
                    threadCount = sharedPrefHelper.getM3u8DownloaderThreadCount(),
                    videoCodec = selectedVideoCodec
                )

                // 2. Execute the download. This suspend fun handles everything.
                val finalOutputFile = hlsDownloader.download(
                    task = task,
                    headers = headers,
                    downloadDir = hlsTmpDir,
                    controller = controller,
                    onProgress = { progress ->
                        onProgress(progress, task, isSizeEstimated = true)
                    }
                )

                // 3. Handle success.
                AppLogger.d("HLS: Strategy download completed successfully.")
                val completedTask = task.also {
                    it.taskState = VideoTaskState.SUCCESS
                    it.filePath = finalOutputFile.absolutePath
                    it.totalSize = finalOutputFile.length()
                    it.downloadSize = it.totalSize
                    it.errorMessage = null
                }
                finishWork(completedTask)

            } catch (e: Exception) {
                // 4. Handle failures, including pause and cancel.
                if (e is CancellationException &&
                    controller.interruptionReason() == FileBasedDownloadController.InterruptionReason.NONE
                ) {
                    return@launch
                }
                when {
                    controller.isCancelRequested() -> {
                        AppLogger.d("HLS: Task $taskId was canceled by user.")
                        finishWork(task.apply { taskState = VideoTaskState.CANCELED })
                        return@launch
                    }

                    controller.isPauseRequested() || e is CancellationException -> {
                        AppLogger.d("HLS: Task $taskId is pausing gracefully.")
                        finishWork(task.also {
                            it.taskState = VideoTaskState.PAUSE
                            it.errorMessage = "Paused"
                        })
                    }
                    // Handle other errors.
                    else -> {
                        AppLogger.e("HLS: Download failed for task $taskId: error=${DiagnosticLogRedaction.errorType(e)}")
                        finishWork(task.also {
                            it.taskState = VideoTaskState.ERROR
                            it.errorMessage = "HLS download failed: ${e.message}"
                        })
                    }
                }
            }
        }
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

            handleTaskCompletion(item)
            downloadQueueManager.onTaskTerminal(taskId, item.taskState, item.errorMessage ?: item.lineInfo)

            val notificationData = notificationsHelper.createNotificationBuilder(item.also {
                if (item.taskState == VideoTaskState.SUCCESS) {
                    it.lineInfo = "Success"
                }
            })
            showNotificationFinal(notificationData.first, notificationData.second)

            val result =
                if (item.taskState == VideoTaskState.ERROR) Result.failure() else Result.success()
            completeWork(result)
        } catch (e: Throwable) {
            AppLogger.e("SuperX: Finishing task $taskId failed error=${DiagnosticLogRedaction.errorType(e)}")
            downloadTaskLogger.error(taskId, "SuperX download finish failed", e)
            completeWork(Result.failure())
        }
    }

    override fun onWorkCancelled() {
        setDone()
        workerScope.cancel()
    }

    override fun afterDone() {
        activeControllers.clear()
        workerScope.cancel()
    }

    private fun handleTaskCompletion(item: VideoTaskItem) {
        val finalProgress = Progress(item.downloadSize, item.totalSize)

        when (item.taskState) {
            VideoTaskState.CANCELED -> {
                // for cancellation path should be specified separately
                val taskDir = fileUtil.tmpDir.resolve(taskId)
                AppLogger.d("Task cancelled by user, removing task's dir: $taskDir")
                taskDir.deleteRecursively()
                saveProgress(item.mId, finalProgress, item.taskState, "Canceled")
            }

            VideoTaskState.SUCCESS -> {
                val sourcePath = item.filePath?.let(::File)
                if (sourcePath == null || !sourcePath.isFile) {
                    markPublicationError(
                        item,
                        finalProgress,
                        "Downloaded source is not available for publication"
                    )
                    return
                }
                val requestedName = File(item.fileName.orEmpty()).name.ifBlank { "download.mp4" }
                val targetFile = fileUtil.uniqueMediaTarget(
                    applicationContext,
                    File(fileUtil.folderDir, requestedName)
                )
                val targetPath = targetFile.path
                val from = sourcePath.toUri()
                val to = targetFile.toUri()
                AppLogger.d("MOVING FILE $from to -> $to")
                saveProgress(
                    item.mId,
                    finalProgress,
                    VideoTaskState.PREPARE,
                    "Downloaded, moving...",
                    isLive = item.isLive
                )
                val fileMovedResult = try {
                    fileUtil.moveMediaWithReason(applicationContext, from, to)
                } catch (error: Throwable) {
                    markPublicationError(
                        item, finalProgress, "Error moving file", error
                    )
                    return
                }
                if (!fileMovedResult.ok) {
                    val detail = fileMovedResult.detail?.takeIf { it.isNotBlank() }
                        ?: fileMovedResult.reason ?: "Error moving file"
                    markPublicationError(
                        item,
                        finalProgress,
                        fileMovedResult.reason ?: "Error moving file",
                        detail = detail
                    )
                    return
                }

                val finalUri = try {
                    fileUtil.resolveMediaUri(applicationContext, targetFile)
                } catch (error: Throwable) {
                    markPublicationError(
                        item,
                        finalProgress,
                        "Published media URI is unavailable",
                        error
                    )
                    return
                }
                if (finalUri == null) {
                    markPublicationError(item, finalProgress, "Published media URI is missing")
                    return
                }

                val validationError = try {
                    DownloadedMediaValidator.validate(
                        applicationContext,
                        finalUri,
                        item.isLive
                    )
                } catch (error: Throwable) {
                    markPublicationError(
                        item,
                        finalProgress,
                        "Downloaded media validation failed",
                        error
                    )
                    return
                }
                if (validationError != null) {
                    markPublicationError(item, finalProgress, validationError)
                    return
                }

                val finalSize = try {
                    fileUtil.getContentLength(applicationContext, finalUri)
                } catch (error: Throwable) {
                    markPublicationError(
                        item,
                        finalProgress,
                        "Published media size is unavailable",
                        error
                    )
                    return
                }
                if (finalSize <= 0L) {
                    markPublicationError(item, finalProgress, "Published media size is invalid")
                    return
                }

                runCatching {
                    progressRepository.updateFinalMediaUri(item.mId, finalUri.toString())
                }.onFailure { error ->
                    AppLogger.e("SuperX: Unable to persist final media URI error=${DiagnosticLogRedaction.errorType(error)}")
                }
                AppLogger.d("SuperX: File moved and validated successfully at $finalUri")
                sourcePath.parentFile?.deleteRecursively()
                item.filePath = targetPath
                item.totalSize = finalSize
                item.downloadSize = finalSize
                item.errorMessage = null
                val successProgress = Progress(finalSize, finalSize)
                saveProgress(
                    item.mId,
                    successProgress,
                    VideoTaskState.SUCCESS,
                    "Success",
                    isLive = item.isLive
                )
            }

            else -> { // ERROR state
                AppLogger.d("SuperX: Task failed with error: ${item.errorMessage}  ${item.taskState}")
                downloadTaskLogger.error(item.mId, "SuperX download failed: ${item.errorMessage ?: "Unknown error"}")
                saveProgress(
                    item.mId,
                    finalProgress,
                    item.taskState,
                    item.errorMessage ?: "Unknown Superx Error"
                )
            }
        }
    }

    private fun markPublicationError(
        item: VideoTaskItem,
        progress: Progress,
        message: String,
        cause: Throwable? = null,
        detail: String? = null
    ) {
        AppLogger.e("SuperX publication failed error=${DiagnosticLogRedaction.errorType(cause)}")
        ErrorLogRecorder.recordPublicationFailure(
            engine = "SuperX",
            taskId = item.mId,
            message = message,
            detail = detail,
            taskLogger = downloadTaskLogger,
            throwable = cause
        )
        item.taskState = VideoTaskState.ERROR
        item.errorMessage = message
        saveProgress(
            item.mId,
            progress,
            VideoTaskState.ERROR,
            message,
            isLive = item.isLive
        )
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

    private fun saveProgress(
        taskId: String,
        progress: Progress,
        downloadStatus: Int,
        infoLine: String = "",
        isLive: Boolean = false,
    ) {
        if (getDone() && downloadStatus == VideoTaskState.DOWNLOADING) {
            return
        }
        // 单条查询取代全表 blockingFirst；SuperX 的 taskId 即 ProgressInfo.id（见 TASK_ID_KEY=videoInfo.id）
        val dbTask = progressRepository.getProgressInfoById(taskId) ?: return
        if (dbTask.downloadStatus == VideoTaskState.SUCCESS) {
            return
        }
        if (downloadStatus == VideoTaskState.CANCELED || dbTask.downloadStatus == VideoTaskState.CANCELED) {
            progressRepository.deleteProgressInfo(dbTask)
            return
        }
        dbTask.downloadStatus = downloadStatus
        dbTask.infoLine = infoLine
        dbTask.isLive = isLive
        dbTask.progressTotal = progress.totalBytes
        dbTask.progressDownloaded = progress.currentBytes
        if (dbTask.logPath.isBlank()) {
            dbTask.logPath = downloadTaskLogger.logPath(taskId)
        }
        if (downloadStatus == VideoTaskState.PREPARE ||
            downloadStatus == VideoTaskState.START ||
            downloadStatus == VideoTaskState.DOWNLOADING
        ) {
            dbTask.startedAt = dbTask.startedAt.takeIf { it > 0 } ?: System.currentTimeMillis()
        }
        if (downloadStatus == VideoTaskState.ERROR || downloadStatus == VideoTaskState.ENOSPC) {
            dbTask.lastError = infoLine
        }
        if (downloadStatus == VideoTaskState.SUCCESS ||
            downloadStatus == VideoTaskState.ERROR ||
            downloadStatus == VideoTaskState.ENOSPC ||
            downloadStatus == VideoTaskState.CANCELED
        ) {
            dbTask.completedAt = System.currentTimeMillis()
        }

        // 按列更新：进度/状态列，queuePosition 不被碰；fragments 原样回传（SuperX 不使用分片）
        progressRepository.updateProgressFields(
            id = dbTask.id,
            downloaded = dbTask.progressDownloaded,
            total = dbTask.progressTotal,
            fragDownloaded = dbTask.fragmentsDownloaded,
            fragTotal = dbTask.fragmentsTotal,
            status = dbTask.downloadStatus,
            infoLine = dbTask.infoLine,
            startedAt = dbTask.startedAt,
            completedAt = dbTask.completedAt,
            lastError = dbTask.lastError,
            logPath = dbTask.logPath,
            isLive = dbTask.isLive
        )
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
        isLIve: Boolean = false,
        isOnMerge: Boolean = false
    ) {
        if (getDone()) return
        val isLIve = isLIve || task.isLive
        if (isOnMerge) {
            showProgress(task.clone(), progress)
            saveProgress(
                task.mId,
                progress,
                VideoTaskState.PREPARE,
                isLive = isLIve,
                infoLine = task.lineInfo
            )
            return
        }
        showProgress(task, progress)

        if (isSizeEstimated || isLIve) {
            saveProgress(
                task.mId,
                progress,
                VideoTaskState.DOWNLOADING,
                isLive = isLIve,
                infoLine = if (isLIve) "Live Recording" else "Downloading..."
            )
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
