package com.myAllVideoBrowser.util.downloaders.custom_downloader

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.work.WorkerParameters
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FfmpegProcessor
import com.myAllVideoBrowser.util.downloaders.DownloadEngineKind
import com.myAllVideoBrowser.util.downloaders.DownloadPublication
import com.myAllVideoBrowser.util.downloaders.DownloadRetryPolicy
import com.myAllVideoBrowser.util.downloaders.clearTaskDirectory
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.GenericDownloadWorkerWrapper
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.Progress
import com.myAllVideoBrowser.util.downloaders.taskDirectory
import java.io.File
import java.net.URL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// TODO: REFACTORING
class CustomRegularDownloaderWorker(appContext: Context, workerParams: WorkerParameters) :
    GenericDownloadWorkerWrapper(appContext, workerParams) {
    internal override val engine = DownloadEngineKind.REGULAR

    private var published: DownloadPublication.Published? = null
    private var outputFileName: String? = null
    private var progressCached: Progress = Progress(0, 0)
    @Volatile
    private var activeDownloader: CustomFileDownloader? = null

    @Volatile
    private var lastFailure: Throwable? = null


    companion object {
        private const val MAX_RETRY_ATTEMPTS = 2
    }

    override suspend fun handleAction(
        action: String, task: VideoTaskItem, headers: Map<String, String>, isFileRemove: Boolean
    ) {
        when (action) {
            GenericDownloader.DownloaderActions.DOWNLOAD -> {
                startDownload(task, headers)
            }

            GenericDownloader.DownloaderActions.CANCEL -> {
                cancelTask(task)
            }

            GenericDownloader.DownloaderActions.PAUSE -> {
                pauseTask(task)
            }

            GenericDownloader.DownloaderActions.RESUME -> {
                startDownload(task, headers)
            }

            GenericDownloader.DownloaderActions.STOP_SAVE_ACTION -> {
                stopAndSave(task)
            }
            else -> throw IllegalArgumentException("Unsupported regular download action")
        }
    }

    override fun finishWork(item: VideoTaskItem?) {
        if (!tryStartFinishing()) return
        val writer = execution
        if (item == null || writer == null || item.mId != writer.id) {
            completeWork(Result.failure())
            return
        }
        val taskId = writer.id
        try {
            if (item.taskState == VideoTaskState.SUCCESS && published == null) {
                item.taskState = VideoTaskState.ERROR
                item.errorMessage = "Error Moving File"
            }
            if (item.taskState == VideoTaskState.ERROR &&
                runAttemptCount < MAX_RETRY_ATTEMPTS && DownloadRetryPolicy.isTransient(lastFailure)
            ) {
                val attempt = runAttemptCount + 1
                val message = "网络暂时中断，稍后自动重试（$attempt/$MAX_RETRY_ATTEMPTS）"
                val retry = writer.checkpoint(info = message, force = true)
                if (retry) {
                    downloadTaskLogger.info(
                        taskId, "DOWNLOAD_RETRY attempt=$attempt reason=${lastFailure?.javaClass?.simpleName}"
                    )
                }
                completeWork(if (retry) Result.retry() else Result.success())
                return
            }

            if (item.taskState == VideoTaskState.CANCELED) {
                downloadQueueManager.withCanceledExecution(taskId, writer.token) {
                    if (!clearTaskDirectory(fileUtil.tmpDir, taskId)) {
                        downloadTaskLogger.warn(taskId, "Retained unverified temporary files")
                    }
                }
            }
            val committed = commitTerminal(item, published)
            if (committed && restoredPayload == null) {
                CustomRegularDownloader.deleteHeadersStringFromSharedPreferences(applicationContext, taskId)
            }
            val failed = item.taskState == VideoTaskState.ERROR || item.taskState == VideoTaskState.ENOSPC
            completeWork(if (committed && failed) Result.failure() else Result.success())
        } catch (e: Throwable) {
            AppLogger.e("Regular finish failed error=${e.javaClass.simpleName}")
            downloadTaskLogger.error(taskId, "Regular download finish failed", e)
            completeWork(Result.failure())
        }
    }

    override fun onWorkCancelled() {
        setDone()
        activeDownloader?.interruptForSystemStop()
    }

    @Synchronized
    private fun handleSuccessfulDownload(item: VideoTaskItem, srcPath: File) {
        if (getDone()) return
        val writer = requireNotNull(execution)
        if (outputFileName == null) {
            return finishWork(item.also {
                it.taskState = VideoTaskState.ERROR
                it.errorMessage = "Missing download output"
            })
        }

        AppLogger.d("handleSuccessfulDownload started for item: ${item.mId}")
        val targetFile = fileUtil.uniqueMediaTarget(
            applicationContext,
            File(fileUtil.folderDir, File(outputFileName!!).name)
        )
        val target = targetFile.path

        var isPreprocessed = false

        val sourcePath: File
        if (!srcPath.exists()) {
            AppLogger.w("Source file not exists in handleSuccessfulDownload: $srcPath")
            sourcePath = File(
                "${
                    File(
                        srcPath.parentFile,
                        "${srcPath.nameWithoutExtension}_processed"
                    )
                }.${srcPath.extension}"
            )

            AppLogger.w("Try preprocessed name ${sourcePath.exists()} $sourcePath")

            if (!sourcePath.exists()) {
                return finishWork(item.also {
                    it.taskState = VideoTaskState.ERROR
                    it.errorMessage = "Downloaded file disappeared"
                })
            }
            isPreprocessed = true
        } else {
            sourcePath = srcPath
        }

        try {
            var isProcessFfmpeg: Boolean = sharedPrefHelper.getIsProcessDownloadFfmpeg()
            if (!isProcessFfmpeg) {
                val isOnlyLive = sharedPrefHelper.getIsProcessOnlyLiveDownloadFfmpeg()
                isProcessFfmpeg = isOnlyLive && item.isLive
            }

            var processedUri: Uri? = null

            val isFlv = item.isLive && item.url.contains(".flv", ignoreCase = true)
            if ((isProcessFfmpeg || isFlv) && !isPreprocessed) {
                val startProgress = Progress(0, sourcePath.length())
                showProgressProcessing(item, startProgress)
                saveProgress(
                    item.mId,
                    startProgress,
                    VideoTaskState.PREPARE,
                    "Ffmpeg processing..."
                )
                AppLogger.d("START FFMPEG PROCESSING... $sourcePath")

                // Determine if it's an FLV stream
                AppLogger.d("IS FLV: $isFlv")
                // The FfmpegProcessor call is now correctly blocking this thread
                processedUri = FfmpegProcessor.getInstance()
                    .processDownload(sourcePath.toUri(), isFlv) { percents ->
                        val percentInt = percents
                        if (percentInt in 1..99) {
                            val currentProgress = Progress(
                                (sourcePath.length() * percents / 100f).toLong(),
                                sourcePath.length()
                            )
                            showProgressProcessing(item, currentProgress)
                        }
                    }
                AppLogger.d("END FFMPEG PROCESSING... $processedUri")
                if (processedUri == null) {
                    throw Error("FFmpeg processing failed")
                }
                val endProgress = Progress(sourcePath.length(), sourcePath.length())
                showProgressProcessing(item, endProgress)
                saveProgress(
                    item.mId,
                    endProgress,
                    VideoTaskState.PREPARE,
                    "Ffmpeg processing success!"
                )
            }

            if (getDone()) return
            val sourceFile = processedUri?.toFile() ?: sourcePath
            val result = DownloadPublication(
                applicationContext, fileUtil, downloadTaskLogger, "Regular"
            ).publish(writer, sourceFile, targetFile, item.isLive)
            if (result == null) {
                completeWork(Result.success())
                return
            }
            published = result
            finishWork(item.apply {
                taskState = VideoTaskState.SUCCESS
                filePath = target
                lineInfo = "Download Success"
                totalSize = result.size
                downloadSize = result.size
            })
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.e("Post-processing failed error=${e.javaClass.simpleName}")
            lastFailure = null // Publication errors must never restart a network download.
            finishWork(item.also {
                it.taskState = VideoTaskState.ERROR
                it.errorMessage = e.message
            })
        }
    }

    private fun getProgressInfo(taskState: Int): String {
        return when (taskState) {
            VideoTaskState.PAUSE -> "PAUSED"
            VideoTaskState.CANCELED -> "CANCELED"
            else -> "ERROR"
        }
    }

    private suspend fun startDownload(taskItem: VideoTaskItem, headers: Map<String, String>) {
        val taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)!!
        downloadTaskLogger.info(taskId, "Regular download started")
        val url = taskItem.url
        if (execution?.checkpoint(status = VideoTaskState.PREPARE, force = true) != true) {
            completeWork(Result.success())
            return
        }
        showProgress(taskItem.also { it.mId = taskId }, progressCached)

        val tmpDir = taskDirectory(fileUtil.tmpDir, taskId).apply { mkdirs() }
        outputFileName = tmpDir.resolve(File(taskItem.fileName).name).toString()
        val token = requireNotNull(execution).token
        if (!downloadQueueManager.withActiveExecution(taskId, token) {
                CustomFileDownloader.resetControls(File(requireNotNull(outputFileName)))
            }
        ) {
            completeWork(Result.success())
            return
        }
        val fixedHeaders = if (restoredPayload != null) headers else decodeCookieHeader(headers)
        updateProgressInfoAndStartDownload(taskItem, taskId, url, fixedHeaders)
    }

    private suspend fun updateProgressInfoAndStartDownload(
        taskItem: VideoTaskItem, taskId: String, url: String, headers: Map<String, String>
    ) {
        val threadCount = sharedPrefHelper.getRegularDownloaderThreadCount()
        val okHttpClient = proxyOkHttpClient.getProxyDownloadOkHttpClient()
        val isForceStreamDownload = sharedPrefHelper.getIsForceStreamDownload()
        val downloader = CustomFileDownloader(
            URL(url),
            File(outputFileName!!),
            threadCount,
            headers,
            okHttpClient,
            createDownloadListener(taskItem, taskId),
            isForceStreamDownload,
            credentialOriginUrl = url,
            controlsPrepared = true
        )
        activeDownloader = downloader
        try {
            currentCoroutineContext().ensureActive()
            downloader.download()
        } finally {
            if (activeDownloader === downloader) activeDownloader = null
        }
    }

    private fun createDownloadListener(taskItem: VideoTaskItem, taskId: String): DownloadListener {
        return object : DownloadListener {
            override fun onSuccess() {
                if (getDone()) return
                AppLogger.d("Download Success, proceeding to post-processing for $outputFileName")
                // DO NOT call finishWork here. Instead, trigger the next step.
                handleSuccessfulDownload(taskItem.also {
                    it.taskState = VideoTaskState.SUCCESS
                    it.mId = taskId
                    it.filePath = outputFileName
                }, File(outputFileName!!))
            }

            override fun onFailure(e: Throwable) {
                if (getDone()) return
                lastFailure = e
                if (e.message == CustomFileDownloader.SYSTEM_INTERRUPTED_ACTION) {
                    AppLogger.d("Regular download execution stopped by WorkManager; preserving resume data.")
                    return
                }

                AppLogger.e("Regular download failed error=${e.javaClass.simpleName}")
                downloadTaskLogger.error(taskId, "Regular download failed: ${e.javaClass.simpleName}")

                val taskState = when (e.message) {
                    CustomFileDownloader.STOPPED_AND_SAVE_ACTION -> VideoTaskState.SUCCESS
                    CustomFileDownloader.PAUSE_ACTION -> VideoTaskState.PAUSE
                    CustomFileDownloader.CANCELED_ACTION -> VideoTaskState.CANCELED
                    else -> if (taskItem.isLive) VideoTaskState.SUCCESS else VideoTaskState.ERROR
                }

                if (e.message == CustomFileDownloader.STOPPED_AND_SAVE_ACTION) {
                    taskItem.apply { this.setIsLive(true) }
                }
                if (taskState == VideoTaskState.SUCCESS || (taskState == VideoTaskState.ERROR && taskItem.isLive)) {
                    val item = taskItem.also {
                        it.taskState = VideoTaskState.SUCCESS
                        it.mId = taskId
                        it.filePath = outputFileName
                    }
                    AppLogger.d("Finishing stopped live task $taskId")
                    handleSuccessfulDownload(item, File(outputFileName!!))
                } else if (taskState == VideoTaskState.PAUSE) {
                    val item = taskItem.also {
                        it.taskState = taskState
                        it.lineInfo = "PAUSED"
                        it.mId = taskId
                    }
                    AppLogger.d("Handling task pause for $taskId")
                    finishWork(item)
                } else {
                    val item = taskItem.also {
                        it.taskState = taskState
                        it.errorMessage = e.message
                        it.mId = taskId
                    }
                    AppLogger.d("Handling failed task $taskId")
                    finishWork(item)
                }
            }

            override fun onProgressUpdate(downloadedBytes: Long, totalBytes: Long) {
                progressCached = Progress(downloadedBytes, totalBytes)
                // 未知长度（total<=0，含 contentLength=-1）钳到 0，不透传负值、不伪造总量；
                // 仅修复 downloaded>total 的越界
                val totalBytesFixed = when {
                    totalBytes <= 0L -> 0L
                    downloadedBytes > totalBytes -> downloadedBytes
                    else -> totalBytes
                }
                onProgress(Progress(downloadedBytes, totalBytesFixed), taskItem.also {
                    it.mId = taskId
                    it.filePath = outputFileName
                })
            }

            override fun onChunkProgressUpdate(
                downloadedBytes: Long,
                allBytesChunk: Long,
                chunkIndex: Int
            ) {
            }

            override fun onChunkFailure(e: Throwable, index: CustomFileDownloader.Chunk) {}
        }
    }

    private fun onProgress(progress: Progress, downloadTask: VideoTaskItem) {
        if (getDone()) return

        progressCached = progress

        if (execution?.checkpoint(
                downloaded = progress.currentBytes, total = progress.totalBytes, live = downloadTask.isLive
            ) == true
        ) {
            val taskItem = VideoTaskItem(downloadTask.url).also {
                it.mId = downloadTask.mId.toString()
                it.downloadSize = downloadTask.downloadSize
                it.fileName = outputFileName?.let { it1 -> File(it1).name } ?: downloadTask.fileName
                it.taskState = VideoTaskState.DOWNLOADING
                it.percent = if (progress.totalBytes > 0) {
                    (progress.currentBytes.toFloat() / progress.totalBytes * 100f)
                } else {
                    0f
                }
            }


            showProgress(taskItem, progress)
        }
    }

    private fun cancelTask(task: VideoTaskItem) {
        val taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)
        if (taskId == null) {
            finishWorkWithFailureTaskId(task)

            return
        }

        val tmpFile = taskDirectory(fileUtil.tmpDir, taskId).resolve(File(task.fileName).name)
        val token = inputData.getString(GenericDownloader.Constants.EXECUTION_TOKEN_KEY).orEmpty()
        downloadQueueManager.withCanceledExecution(taskId, token) {
            if (tmpFile.parentFile?.isDirectory == true) CustomFileDownloader.cancel(tmpFile)
        }

        completeWork(Result.success())
//        finishWork(task.also {
//            it.mId = taskId
//            it.taskState = VideoTaskState.CANCELED
//        })
    }

    private fun pauseTask(task: VideoTaskItem) {
        val taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)

        if (taskId == null) {
            finishWorkWithFailureTaskId(task)

            return
        }

        val tmpFile = taskDirectory(fileUtil.tmpDir, taskId).resolve(File(task.fileName).name)
        val token = inputData.getString(GenericDownloader.Constants.EXECUTION_TOKEN_KEY).orEmpty()
        downloadQueueManager.withPausedExecution(taskId, token) {
            if (tmpFile.parentFile?.isDirectory == true) CustomFileDownloader.pause(tmpFile)
        }

        completeWork(Result.success())
//        finishWork(task.also {
//            it.mId = taskId
//            it.taskState = VideoTaskState.PAUSE
//        })
    }

    private fun stopAndSave(task: VideoTaskItem) {
        val taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)
            ?: return finishWorkWithFailureTaskId(task)

        val tmpFile = taskDirectory(fileUtil.tmpDir, taskId).resolve(File(task.fileName).name)
        outputFileName = tmpFile.path
        AppLogger.d("STOPPING AND SAVING>>>>  $tmpFile")
        val token = inputData.getString(GenericDownloader.Constants.EXECUTION_TOKEN_KEY).orEmpty()
        downloadQueueManager.withActiveExecution(taskId, token) {
            CustomFileDownloader.stopAndSave(tmpFile)
        }
        completeWork(Result.success())
    }

    private fun showProgressProcessing(taskItem: VideoTaskItem, progress: Progress?) {
        val text = "Processing: ${taskItem.fileName}"
        val totalSize = progress?.totalBytes ?: 0
        val downloadSize = progress?.currentBytes ?: 0

        taskItem.apply {
            lineInfo = text
            taskState = VideoTaskState.PREPARE
            this.totalSize = totalSize
            this.downloadSize = downloadSize
            percent = getPercentFromBytes(downloadSize, totalSize)
        }

        val notificationData = notificationsHelper.createNotificationBuilder(taskItem)
        showLongRunningNotificationAsync(notificationData.first, notificationData.second)
    }


    private fun showProgress(taskItem: VideoTaskItem, progress: Progress?) {
        val text = "Downloading: ${taskItem.fileName}"
        val totalSize = progress?.totalBytes ?: 0
        val downloadSize = progress?.currentBytes ?: 0

        taskItem.apply {
            lineInfo = text
            taskState = VideoTaskState.DOWNLOADING
            this.totalSize = totalSize
            this.downloadSize = downloadSize
            percent = getPercentFromBytes(downloadSize, totalSize)
        }

        val notificationData = notificationsHelper.createNotificationBuilder(taskItem)
        showLongRunningNotificationAsync(notificationData.first, notificationData.second)
    }

    private fun saveProgress(
        taskId: String, progress: Progress, downloadStatus: Int, infoLine: String = ""
    ) {
        execution?.takeIf { it.id == taskId }?.checkpoint(
            progress.currentBytes, progress.totalBytes, downloadStatus, infoLine, force = true
        )
    }

    private fun decodeCookieHeader(headers: Map<String, String>): Map<String, String> {
        val fixedHeaders = headers.toMutableMap()
        headers.forEach { (key, value) ->
            if (key == "Cookie") {
                fixedHeaders[key] = try {
                    String(Base64.decode(value, Base64.DEFAULT))
                } catch (e: IllegalArgumentException) {
                    AppLogger.w("Cookie header is not valid Base64 (length=${value.length}), using raw value")
                    value
                }
            }
        }
        return fixedHeaders
    }

    private fun finishWorkWithFailureTaskId(task: VideoTaskItem) {
        AppLogger.d("Cannot finish work because taskId is null")
        try {
            completeWork(Result.failure())
        } catch (e: Throwable) {
            AppLogger.e("Regular resume failed error=${e.javaClass.simpleName}")
        }
    }
}
