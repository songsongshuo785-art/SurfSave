package com.myAllVideoBrowser.util.downloaders.youtubedl_downloader

import android.content.Context
import android.util.Base64
import androidx.work.WorkerParameters
import com.google.gson.Gson
import com.myAllVideoBrowser.DLApplication
import com.myAllVideoBrowser.data.local.model.Proxy
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.CookieUtils
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import com.myAllVideoBrowser.util.downloaders.DownloadEngineKind
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.GenericDownloadWorkerWrapper
import com.myAllVideoBrowser.util.media.FormatCodecEvidence
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

internal fun dispatchYoutubeDlInitializationTerminalCommit(
    terminalEffectsAvailable: Boolean,
    applyTerminalEffects: () -> Unit,
    advanceQueue: () -> Unit
) {
    if (terminalEffectsAvailable) {
        applyTerminalEffects()
    } else {
        advanceQueue()
    }
}

class YoutubeDlDownloaderWorker(appContext: Context, workerParams: WorkerParameters) :
    GenericDownloadWorkerWrapper(appContext, workerParams) {
    internal override val engine = DownloadEngineKind.YTDLP

    companion object {
        const val IS_FINISHED_DOWNLOAD_ACTION_ERROR_KEY = "IS_FINISHED_DOWNLOAD_ACTION_ERROR_KEY"
        const val DOWNLOAD_FILENAME_KEY = "download_filename"
        const val IS_FINISHED_DOWNLOAD_ACTION_KEY = "action"
        private const val UPDATE_INTERVAL = 1000
    }

    private lateinit var tmpFile: File
    private var cookieFile: File? = null
    private var taskId = ""
    private var executionToken = ""
    @Volatile
    private var executionKey = ""
    private lateinit var executionResources: YoutubeDlExecutionResources
    private lateinit var finalizationCoordinator: YoutubeDlFinalizationCoordinator
    private lateinit var terminalEffects: YoutubeDlTerminalEffects
    @Volatile
    var time = 0L

    override suspend fun executeAction() {
        bindExecutionInput()
        val action = inputData.getString(GenericDownloader.Constants.ACTION_KEY)
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("yt-dlp action is missing")
        if (!restoreExecution(action)) {
            completeWork(Result.success())
            return
        }
        executionResources = YoutubeDlExecutionResources(fileUtil)
        val publisher = YoutubeDlMediaPublisher(
            applicationContext,
            fileUtil,
            downloadTaskLogger
        ).apply { bindTask(taskId) }
        finalizationCoordinator = YoutubeDlFinalizationCoordinator(
            progressRepository,
            publisher
        )
        terminalEffects = YoutubeDlTerminalEffects(
            applicationContext as DLApplication,
            progressRepository,
            notificationsHelper,
            downloadQueueManager,
            downloadTaskLogger
        )
        currentCoroutineContext().ensureActive()
        handleAction(
            action,
            getTaskFromInput(),
            emptyMap(),
            inputData.getBoolean(GenericDownloader.Constants.IS_FILE_REMOVE_KEY, false)
        )
    }

    override fun afterDone() {
        cookieFile?.let { CookieUtils.deleteTemporaryCookieFile(it) }
        cookieFile = null
    }

    private val process = YoutubeDlProcessExecution()

    override fun onWorkCancelled() {
        process.stopActive(::destroyExecutionProcess)
    }

    override suspend fun handleAction(
        action: String, task: VideoTaskItem, headers: Map<String, String>, isFileRemove: Boolean
    ) {
        if (currentExecutionFor(action) == null) {
            completeWork(Result.success())
            return
        }
        when (action) {
            GenericDownloader.DownloaderActions.DOWNLOAD -> startDownload(task)
            GenericDownloader.DownloaderActions.RESUME -> resumeDownload(task)
            GenericDownloader.DownloaderActions.PAUSE -> pauseDownload()
            GenericDownloader.DownloaderActions.CANCEL -> cancelDownload(isFileRemove)
            GenericDownloader.DownloaderActions.STOP_SAVE_ACTION -> stopAndSave(task)
            GenericDownloader.DownloaderActions.RECOVER_FINALIZATION -> recoverFinalization()
            else -> throw IllegalArgumentException("Unsupported yt-dlp action: $action")
        }
    }

    private fun stopAndSave(task: VideoTaskItem) {
        destroyExecutionProcess()
        tmpFile = executionResources.prepare(taskId, executionKey, true)
        val source = executionResources.findStopAndSaveSource(tmpFile)
        val requestedName = task.fileName.orEmpty()
            .ifBlank { task.title.orEmpty() }
            .ifBlank { "download" }
        val target = uniqueTargetFor(
            "${File(requestedName).nameWithoutExtension.ifBlank { "download" }}.mp4"
        )
        finalizeCandidate(source?.absolutePath.orEmpty(), target.absolutePath)
    }

    private suspend fun startDownload(
        task: VideoTaskItem, isContinue: Boolean = false
    ) {
        downloadTaskLogger.info(taskId, "yt-dlp execution started")
        val payload = restoredPayload
        val vFormat = if (payload == null) deserializeVideoFormat()
            else requireNotNull(payload.selection).format()
        val url = payload?.url ?: inputData.getString(GenericDownloader.Constants.ORIGIN_KEY)
            ?.takeIf { it.isNotBlank() }
            ?: inputData.getString(GenericDownloader.Constants.URL_KEY)
                ?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("yt-dlp URL is missing")
        val taskTitle = task.title.orEmpty().ifBlank { task.fileName.orEmpty() }
        hideNotifications(taskId)
        val request = YoutubeDLRequest(url)
        cookieFile = CookieUtils.addCookiesToRequest(url, request)
        tmpFile = executionResources.prepare(taskId, executionKey, isContinue)
        val shouldContinue = isContinue || !tmpFile.listFiles().isNullOrEmpty()
        configureYoutubedlRequest(
            request,
            vFormat,
            task.fileName.orEmpty().ifBlank { taskTitle },
            shouldContinue
        )

        task.taskState = VideoTaskState.DOWNLOADING
        if (!saveProgress(
            taskId,
            line = LineInfo(taskId, 0.0, 0.0, sourceLine = "Starting..."),
            task
        )) {
            completeWork(Result.success())
            return
        }
        showProgress(taskId, taskTitle, 0, "Starting...", tmpFile)

        if (!fileUtil.isFreeSpaceAvailable()) {
            commitActiveError("Not enough space")
            return
        }
        startDownloadProcess(request, task, taskId)
    }

    private suspend fun resumeDownload(task: VideoTaskItem) {
        startDownload(task, true)
    }

    private fun pauseDownload() {
        destroyExecutionProcess()
        commitPause(progressRepository.getProgressInfoById(taskId))
    }

    private fun commitPause(current: ProgressInfo?) {
        execution?.flush()
        val infoLine = if (current?.queuedForLater == true) "Saved for later" else "Paused"
        val committed = progressRepository.commitYtDlpPause(taskId, executionToken, infoLine)
        checkAffectedRows(committed, "commit pause")
        if (committed == 1) applyTerminalEffects(VideoTaskState.PAUSE)
        completeWork(Result.success())
    }

    private fun cancelDownload(removeFileFromWorkData: Boolean) {
        destroyExecutionProcess()
        val current = progressRepository.getProgressInfoById(taskId)
        commitCanceled(current?.removePartialOnCancel == true || removeFileFromWorkData)
    }

    private fun commitCanceled(removePartial: Boolean) {
        execution?.flush()
        val committed = progressRepository.commitYtDlpCanceled(
            taskId,
            executionToken,
            System.currentTimeMillis()
        )
        checkAffectedRows(committed, "commit cancel")
        if (committed == 1) {
            applyTerminalEffects(VideoTaskState.CANCELED) {
                if (removePartial) executionResources.deleteExecution(taskId, executionKey)
            }
        }
        completeWork(Result.success())
    }

    private suspend fun startDownloadProcess(
        request: YoutubeDLRequest, task: VideoTaskItem, taskId: String
    ) {
        val progress = YoutubeDlProgressMonitor()
        val monitorTask = task.clone()
        val context = currentCoroutineContext()
        context.ensureActive()
        val response = try {
            process.execute(
                key = executionKey,
                monitor = { monitorDownloadProcess(taskId, monitorTask, progress) }
            ) {
                YoutubeDL.getInstance().execute(request, executionKey) progressLine@{ pr, _, line ->
                    if (!context.isActive || getDone()) return@progressLine
                    progress.output(line, pr.toInt())
                    val lineInfo = try {
                        parseInfoFromLine(line)
                    } catch (error: Exception) {
                        AppLogger.w("yt-dlp progress parse failed error=${error.javaClass.simpleName}")
                        null
                    }
                    val total = (lineInfo?.total ?: 0).toLong()
                    val downloaded = (total * (pr / 100.0)).toLong().coerceAtLeast(0)
                    val sample = task.clone().apply {
                        percent = pr
                        totalSize = total
                        downloadSize = downloaded
                        taskState = VideoTaskState.DOWNLOADING
                    }
                    if (saveProgress(taskId, lineInfo, sample)) {
                        showProgress(
                            taskId, task.title.orEmpty().ifBlank { task.fileName.orEmpty() },
                            pr.toInt(), line, tmpFile
                        )
                    }
                    val now = System.currentTimeMillis()
                    if (now - time > UPDATE_INTERVAL) {
                        time = now
                        if (!fileUtil.isFreeSpaceAvailable()) {
                            destroyExecutionProcess()
                            if (context.isActive && !getDone()) commitActiveError("Not enough space")
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!getDone()) handleExecutionError(error, task)
            return
        }
        currentCoroutineContext().ensureActive()
        if (!getDone()) handleDownloadResponse(response)
    }

    private fun handleDownloadResponse(response: YoutubeDLResponse) {
        if (getDone()) return
        if (response.exitCode != 0) {
            commitActiveError("yt-dlp exited with code ${response.exitCode}")
            return
        }
        val source = executionResources.findFinalMedia(tmpFile)
        if (source == null) {
            commitActiveError("yt-dlp completed without a media file")
            return
        }
        val target = uniqueTargetFor(source.name)
        finalizeCandidate(source.absolutePath, target.absolutePath)
    }

    private fun configureYoutubedlRequest(
        request: YoutubeDLRequest, vFormat: VideoFormatEntity, fileName: String, isContinue: Boolean
    ) {
        request.addOption("--progress")

        val threadsCount = sharedPrefHelper.getM3u8DownloaderThreadCount()
        request.addOption("-N", threadsCount)

        val isAudioOnly = FormatCodecEvidence.isAudioOnly(vFormat.vcodec, vFormat.acodec)

        if (isAudioOnly) {
            request.addOption("--audio-quality", "0")
            request.addOption("--extract-audio")
            request.addOption("--audio-format", "mp3")
        } else {
            // D2：只有「明确的视频 codec + 明确的音轨缺失」才追加 `+bestaudio`。
            // 缺省/未知 codec（html5/generic 解析的典型形态）不再当成 video-only：
            // 否则给一条完整 MP4 追加 `+bestaudio`，yt-dlp 会直接报
            // `Requested format is not available`（Hanime1 22554 的真实失败路径）。
            val formatSelector = requireNotNull(
                FormatCodecEvidence.formatSelector(vFormat.formatId, vFormat.vcodec, vFormat.acodec)
            ) { "yt-dlp: audio-only format reached the video selector branch." }
            request.addOption("-f", formatSelector)

            request.addOption("--recode-video", "mp4")
            request.addOption("--merge-output-format", "mp4")
        }


        // any another downloader has issues
        request.addOption("--hls-prefer-native")
        // without this download will start again from beginning after error
        request.addOption("--hls-use-mpegts")

        if (isContinue) {
            request.addOption("--continue")
        }

//        $youtube-dl --proxy http://user:password@your_proxy.com:port url
        val currentProxy = proxyController.getCurrentRunningProxy()
        if (currentProxy != Proxy.noProxy()) {
            val (user, password) = proxyController.getProxyCredentials()
            if (user.isNotEmpty() && password.isNotEmpty()) {
                request.addOption(
                    "--proxy",
                    "http://${user}:${password}@${currentProxy.host}:${currentProxy.port}"
                )
            } else {
                request.addOption("--proxy", "${currentProxy.host}:${currentProxy.port}")
            }
        }

        request.addOption("-o", youtubeDlOutputTemplate(tmpFile, fileName))

        // --add-header applies to every request the extractor makes, including other hosts.
        MediaRequestHeaderPolicy.forTarget(vFormat.httpHeaders.orEmpty(), "", vFormat.url.orEmpty())
            .forEach { (name, value) -> request.addOption("--add-header", "$name:$value") }
    }

    private suspend fun monitorDownloadProcess(
        taskId: String, task: VideoTaskItem, progress: YoutubeDlProgressMonitor
    ) {
        while (currentCoroutineContext().isActive && !getDone()) {
            val size = try {
                FileUtil.calculateFolderSize(tmpFile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLogger.w("yt-dlp directory probe failed error=${error.javaClass.simpleName}")
                return
            }
            currentCoroutineContext().ensureActive()
            when (progress.sample(size)) {
                YoutubeDlProgressMonitor.Sample.STOP -> return
                YoutubeDlProgressMonitor.Sample.WAIT -> Unit
                YoutubeDlProgressMonitor.Sample.LIVE -> {
                    val display = FileUtil.getFileSizeReadable(size.toDouble())
                    val line = LineInfo(
                        "LIVE", size.toDouble(), size.toDouble(),
                        sourceLine = "Downloading live stream...downloaded: $display, press stop and save, to stop downloading and save downloaded at any time...!"
                    )
                    task.taskState = VideoTaskState.DOWNLOADING
                    task.lineInfo = display
                    task.downloadSize = size
                    task.totalSize = size
                    if (saveProgress(taskId, line, task)) {
                        showProgress(
                            taskId, task.title.orEmpty().ifBlank { task.fileName.orEmpty() },
                            99, "Downloading Live Stream... $display", tmpFile
                        )
                    }
                }
            }
            delay(UPDATE_INTERVAL.toLong())
        }
    }

    private fun handleExecutionError(throwable: Throwable, task: VideoTaskItem) {
        downloadTaskLogger.error(
            taskId,
            "yt-dlp process failed",
            throwable
        )
        val current = progressRepository.getProgressInfoById(taskId)
        if (current == null || current.executionToken != executionToken) {
            completeWork(Result.success())
            return
        }
        when {
            current.downloadStatus == VideoTaskState.PAUSING &&
                current.stopReason == YoutubeDlStopReason.STOP_AND_SAVE -> stopAndSave(task)
            current.downloadStatus == VideoTaskState.PAUSING -> commitPause(current)
            current.downloadStatus == VideoTaskState.CANCELING ->
                commitCanceled(current.removePartialOnCancel)
            current.downloadStatus == VideoTaskState.FINALIZING -> recoverFinalization()
            current.downloadStatus.isStableState() -> completeWork(Result.success())
            throwable is YoutubeDL.CanceledException ->
                commitActiveError("yt-dlp process stopped unexpectedly")
            else -> commitActiveError(throwable.message ?: "yt-dlp download failed")
        }
    }

    //[download]   0.3% of ~  49.94MiB at  438.62KiB/s ETA 04:41 (frag 2/201)
    private fun parseInfoFromLine(line: String?): LineInfo? {
        if (line == null || !line.startsWith("[download]")) {
            return if (line != null) LineInfo("download", 0.0, 0.0, sourceLine = line) else null
        }

        val parts = line.split(Regex(" +"))
        val percent = parts[1].replace("%", "").trim().toDoubleOrNull() ?: return null

        val totalStrIndex = if (line.contains("~")) 4 else 3
        val totalStr = parts[totalStrIndex]

        val unitMatcher = Regex("\\p{L}").find(totalStr) ?: return null
        val totalValue =
            totalStr.substring(0, unitMatcher.range.first).toDoubleOrNull() ?: return null
        val totalUnit = totalStr.substring(unitMatcher.range.first)
        val totalParsed = LineInfo.parse("$totalValue $totalUnit")

        val fragInfo = parts.last().let {
            if (it.contains(")")) {
                val (downloadedFragStr, totalFragStr) = it.split("/")
                val downloadedFrag = downloadedFragStr.replace("(frag ", "").toIntOrNull()
                val totalFrag = totalFragStr.replace(") ", "").toIntOrNull()
                downloadedFrag to totalFrag
            } else {
                null to null
            }
        }

        return LineInfo(
            "download",
            totalParsed * percent / 100,
            totalParsed,
            fragInfo.first,
            fragInfo.second,
            sourceLine = line
        )
    }

    private class LineInfo(
        val id: String,
        val progress: Double,
        val total: Double,
        val fragDownloaded: Int? = null,
        val fragTotal: Int? = null,
        val sourceLine: String
    ) {
        companion object {
            private const val KB_FACTOR: Long = 1000
            private const val KIB_FACTOR: Long = 1024
            private const val MB_FACTOR = 1000 * KB_FACTOR
            private const val MIB_FACTOR = 1024 * KIB_FACTOR
            private const val GB_FACTOR = 1000 * MB_FACTOR
            private const val GIB_FACTOR = 1024 * MIB_FACTOR

            fun parse(arg0: String): Double {
                val spaceNdx = arg0.indexOf(" ")
                val ret = arg0.substring(0, spaceNdx).toDouble()
                when (arg0.substring(spaceNdx + 1)) {
                    "GB" -> return ret * GB_FACTOR
                    "GiB" -> return ret * GIB_FACTOR
                    "MB" -> return ret * MB_FACTOR
                    "MiB" -> return ret * MIB_FACTOR
                    "KB" -> return ret * KB_FACTOR
                    "KiB" -> return ret * KIB_FACTOR
                    "B" -> return ret
                }
                return (-1).toDouble()
            }
        }

        override fun toString(): String {
            return "${FileUtil.getFileSizeReadable(progress)} / ${
                FileUtil.getFileSizeReadable(
                    total
                )
            }  frag: $fragDownloaded / $fragTotal"
        }
    }

    private fun showProgress(
        taskId: String, name: String, progress: Int, line: String, tmpFile: File
    ) {
        val text = line.replace(tmpFile.toString(), "")

        val taskItem = VideoTaskItem("").also {
            it.mId = taskId
            it.fileName = name
            it.taskState = VideoTaskState.DOWNLOADING
            it.percent = progress.toFloat()
            it.lineInfo = text
        }
        val data = notificationsHelper.createNotificationBuilder(taskItem)

        showLongRunningNotificationAsync(data.first, data.second)
    }


    override fun finishWork(item: VideoTaskItem?) {
        val failed = item?.taskState == VideoTaskState.ERROR ||
            item?.taskState == VideoTaskState.ENOSPC
        completeWork(if (failed) Result.failure() else Result.success())
    }

    private fun saveProgress(
        taskId: String, line: LineInfo? = null, task: VideoTaskItem
    ): Boolean {
        if (getDone()) return false
        val writer = execution?.takeIf { it.id == taskId } ?: return false
        return writer.checkpoint(
            downloaded = task.downloadSize.takeIf { it > 0L },
            total = line?.total?.takeIf { it > 0.0 }?.toLong() ?: task.totalSize.takeIf { it > 0L },
            fragments = line?.fragDownloaded,
            fragmentCount = line?.fragTotal,
            info = line?.sourceLine.orEmpty(),
            live = line?.id == "LIVE"
        )
    }

    private fun deserializeVideoFormat(): VideoFormatEntity {
        val raw = YoutubeDlDownloader.loadHeadersStringFromSharedPreferences(
            applicationContext,
            executionKey
        ) ?: throw IllegalStateException("yt-dlp format cache is missing")
        val decompressed = YoutubeDlDownloader.decompressString(raw)
        val json = String(Base64.decode(decompressed, Base64.DEFAULT), Charsets.UTF_8)
        return Gson().fromJson(json, VideoFormatEntity::class.java)
            ?: throw IllegalStateException("yt-dlp format cache is invalid")
    }

    private fun bindExecutionInput() {
        taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY).orEmpty()
        executionToken = inputData.getString(GenericDownloader.Constants.EXECUTION_TOKEN_KEY).orEmpty()
        executionKey = inputData.getString(GenericDownloader.Constants.EXECUTION_KEY).orEmpty()
        require(taskId.isNotBlank()) { "yt-dlp task id is missing" }
        require(executionToken.isNotBlank()) { "yt-dlp execution token is missing" }
        require(executionKey.isNotBlank()) { "yt-dlp execution key is missing" }
        require(executionKey == YoutubeDlDownloader.executionKey(taskId, executionToken)) {
            "yt-dlp execution key does not match its task and token"
        }
    }

    private fun currentExecutionFor(action: String): ProgressInfo? {
        val current = progressRepository.getProgressInfoById(taskId) ?: return null
        if (current.executionToken != executionToken) return null
        val accepted = when (action) {
            GenericDownloader.DownloaderActions.DOWNLOAD,
            GenericDownloader.DownloaderActions.RESUME ->
                current.stopReason == YoutubeDlStopReason.NONE &&
                    current.downloadStatus.isActiveYtDlpState()
            GenericDownloader.DownloaderActions.PAUSE ->
                current.downloadStatus == VideoTaskState.PAUSING &&
                    current.stopReason == YoutubeDlStopReason.PAUSE
            GenericDownloader.DownloaderActions.CANCEL ->
                current.downloadStatus == VideoTaskState.CANCELING &&
                    current.stopReason == YoutubeDlStopReason.CANCEL
            GenericDownloader.DownloaderActions.STOP_SAVE_ACTION ->
                current.downloadStatus == VideoTaskState.PAUSING &&
                    current.stopReason == YoutubeDlStopReason.STOP_AND_SAVE
            GenericDownloader.DownloaderActions.RECOVER_FINALIZATION ->
                current.downloadStatus == VideoTaskState.FINALIZING
            else -> false
        }
        return current.takeIf { accepted }
    }

    private fun recoverFinalization() {
        val current = progressRepository.getProgressInfoById(taskId)
        if (current == null || current.executionToken != executionToken) {
            completeWork(Result.success())
            return
        }
        handleFinalizationResult(finalizationCoordinator.recover(current))
    }

    private fun finalizeCandidate(sourcePath: String, targetPath: String) {
        execution?.flush()
        handleFinalizationResult(
            finalizationCoordinator.claimAndFinalize(
                taskId,
                executionToken,
                sourcePath,
                targetPath
            )
        )
    }

    private fun handleFinalizationResult(result: YoutubeDlFinalizationCoordinator.Result) {
        when (result) {
            YoutubeDlFinalizationCoordinator.Result.NotOwner -> completeWork(Result.success())
            is YoutubeDlFinalizationCoordinator.Result.Committed -> {
                applyTerminalEffects(
                    result.status,
                    result.error,
                    result.targetPath
                ) {
                    if (result.status == VideoTaskState.SUCCESS) {
                        executionResources.deleteExecution(taskId, executionKey)
                    }
                }
                completeWork(
                    if (result.status == VideoTaskState.SUCCESS) Result.success()
                    else Result.failure()
                )
            }
        }
    }

    private fun commitActiveError(rawError: String) {
        execution?.flush()
        val error = cleanError(rawError)
        val committed = progressRepository.commitYtDlpError(
            taskId,
            executionToken,
            System.currentTimeMillis(),
            error
        )
        checkAffectedRows(committed, "commit error")
        if (committed == 1) {
            applyTerminalEffects(VideoTaskState.ERROR, error)
            completeWork(Result.failure())
        } else {
            completeWork(Result.success())
        }
    }

    private fun uniqueTargetFor(fileName: String): File {
        val safeName = File(fileName).name.ifBlank { "download.mp4" }
        return fileUtil.uniqueMediaTarget(
            applicationContext,
            File(fileUtil.folderDir, safeName)
        )
    }

    private fun destroyExecutionProcess(key: String = executionKey) {
        if (key.isBlank()) return
        try {
            YoutubeDL.getInstance().destroyProcessById(key)
        } catch (error: Throwable) {
            AppLogger.e("yt-dlp stop failed error=${error.javaClass.simpleName}")
        }
    }

    private fun applyTerminalEffects(
        status: Int,
        error: String = "",
        outputPath: String = "",
        cleanup: () -> Unit = {}
    ) {
        try {
            terminalEffects.apply(taskId, executionToken, status, error, outputPath, cleanup)
        } catch (effectError: Throwable) {
            AppLogger.e("yt-dlp terminal effects failed for $taskId error=${effectError.javaClass.simpleName}")
            try {
                downloadQueueManager.onYtDlpTerminal()
            } catch (scheduleError: Throwable) {
                AppLogger.e("yt-dlp fallback queue scheduling failed for $taskId error=${scheduleError.javaClass.simpleName}")
            }
        }
    }

    internal override fun initializationFailed(error: Throwable) {
        AppLogger.e("yt-dlp worker initialization failed for $taskId error=${error.javaClass.simpleName}")
        try {
            val action = inputData.getString(GenericDownloader.Constants.ACTION_KEY).orEmpty()
            if (taskId.isBlank() || executionToken.isBlank()) {
                completeWork(Result.failure())
                return
            }
            val message = cleanError(error.message ?: "yt-dlp worker initialization failed")
            val committed = progressRepository.commitYtDlpError(
                taskId,
                executionToken,
                System.currentTimeMillis(),
                message
            )
            checkAffectedRows(committed, "commit initialization error")
            if (committed == 1) {
                dispatchYoutubeDlInitializationTerminalCommit(
                    terminalEffectsAvailable = ::terminalEffects.isInitialized,
                    applyTerminalEffects = {
                        applyTerminalEffects(VideoTaskState.ERROR, message)
                    },
                    advanceQueue = ::advanceQueueAfterInitializationFailure
                )
                completeWork(Result.failure())
                return
            }

            val current = progressRepository.getProgressInfoById(taskId)
            if (current == null ||
                current.executionToken != executionToken ||
                current.downloadStatus.isStableState()
            ) {
                completeWork(Result.success())
                return
            }
            val controlAction = action == GenericDownloader.DownloaderActions.PAUSE ||
                action == GenericDownloader.DownloaderActions.CANCEL ||
                action == GenericDownloader.DownloaderActions.STOP_SAVE_ACTION ||
                action == GenericDownloader.DownloaderActions.RECOVER_FINALIZATION
            completeWork(if (controlAction) Result.retry() else Result.failure())
        } catch (commitError: Throwable) {
            AppLogger.e("Failed to persist yt-dlp initialization error for $taskId error=${commitError.javaClass.simpleName}")
            completeWork(Result.failure())
        }
    }

    private fun advanceQueueAfterInitializationFailure() {
        try {
            downloadQueueManager.onYtDlpTerminal()
        } catch (scheduleError: Throwable) {
            AppLogger.e(
                "Failed to advance queue after yt-dlp initialization error for $taskId " +
                    "error=${scheduleError.javaClass.simpleName}"
            )
        }
    }

    private fun cleanError(raw: String): String {
        return sanitizeYoutubeDlError(raw, "yt-dlp download failed")
    }

    private fun checkAffectedRows(rows: Int, operation: String) {
        check(rows in 0..1) { "yt-dlp $operation updated $rows rows" }
    }

    private fun Int.isActiveYtDlpState(): Boolean {
        return this == VideoTaskState.PREPARE ||
            this == VideoTaskState.START ||
            this == VideoTaskState.DOWNLOADING ||
            this == VideoTaskState.PROXYREADY
    }

    private fun Int.isStableState(): Boolean {
        return this == VideoTaskState.PAUSE ||
            this == VideoTaskState.CANCELED ||
            this == VideoTaskState.SUCCESS ||
            this == VideoTaskState.ERROR ||
            this == VideoTaskState.ENOSPC
    }

    private fun hideNotifications(taskId: String) {
        notificationsHelper.hideNotification(taskId.hashCode())
        notificationsHelper.hideNotification(taskId.hashCode() + 1)
    }
}

internal fun youtubeDlOutputTemplate(directory: File, requestedName: String): String {
    val baseName = File(requestedName).nameWithoutExtension.ifBlank { "download" }
    return "${directory.absolutePath}/$baseName.%(ext)s"
}
