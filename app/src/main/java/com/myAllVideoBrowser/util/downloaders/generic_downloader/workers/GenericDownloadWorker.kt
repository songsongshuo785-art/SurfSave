package com.myAllVideoBrowser.util.downloaders.generic_downloader.workers

import android.content.Context
import android.os.Build
import android.util.Base64
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.myAllVideoBrowser.data.repository.ProgressRepository
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.downloaders.DownloadEngineKind
import com.myAllVideoBrowser.util.downloaders.DownloadWorkPayload
import com.myAllVideoBrowser.util.downloaders.DownloadWorkReference
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.proxy_utils.ProxyService
import java.io.File
import java.io.Serializable
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

abstract class GenericDownloadWorker(appContext: Context, workerParams: WorkerParameters) :
    CoroutineWorker(appContext, workerParams) {
    @Inject
    lateinit var progressRepository: ProgressRepository
    internal abstract val engine: DownloadEngineKind
    internal var restoredPayload: DownloadWorkPayload? = null
        private set

    /** A versioned input never falls back to legacy preferences, even for a stale execution. */
    internal fun restoreExecution(action: String): Boolean {
        val id = requireNotNull(inputData.getString(GenericDownloader.Constants.TASK_ID_KEY))
        val current = progressRepository.getProgressInfoById(id)
        if (!DownloadWorkReference.usesRoom(inputData)) {
            // A pre-upgrade worker cannot resume a task that has since been reclaimed.
            return current?.executionToken.orEmpty() ==
                inputData.getString(GenericDownloader.Constants.EXECUTION_TOKEN_KEY).orEmpty() &&
                (current != null || action == GenericDownloader.DownloaderActions.CANCEL)
        }
        restoredPayload = DownloadWorkReference.restore(inputData, current, engine)
        return restoredPayload != null
    }

    @Volatile
    private lateinit var continuation: CancellableContinuation<Result>
    private val fileDir: String = File(
        applicationContext.filesDir.absolutePath, FileUtil.FOLDER_NAME
    ).absolutePath

    private val finishing = AtomicBoolean(false)
    private val continuationCompleted = AtomicBoolean(false)

    private companion object {
        const val STOP_REASON_UNAVAILABLE = Int.MIN_VALUE
    }

    abstract fun finishWork(item: VideoTaskItem?)

    abstract fun handleAction(
        action: String, task: VideoTaskItem, headers: Map<String, String>, isFileRemove: Boolean
    )

    open fun onWorkCancelled() {
    }

    open fun fixFileName(fileName: String): String {
        val currentFile = File(fileName)
        if (!currentFile.exists()) return fileName

        var counter = 1
        var fixedFileName: File
        do {
            fixedFileName =
                File(currentFile.parent, "${currentFile.nameWithoutExtension}_cp$counter.mp4")
            counter++
        } while (fixedFileName.exists())

        return fixedFileName.absolutePath
    }

    open fun getTaskFromInput(): VideoTaskItem {
        val url = restoredPayload?.url ?: inputData.getString(GenericDownloader.Constants.URL_KEY)
        val fileName = restoredPayload?.fileName
            ?: inputData.getString(GenericDownloader.Constants.FILENAME_KEY)
            ?: url.hashCode().toString()
        val title = restoredPayload?.title ?: inputData.getString(GenericDownloader.Constants.TITLE_KEY)
        val taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)

        return VideoTaskItem(url).apply {
            mId = taskId
            this.title = title
            this.fileName = fileName
            saveDir = fileDir
            filePath = File(saveDir).resolve(fileName).toString()
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine<Result> { continuation ->
            setWorkContinuation(continuation)
            continuation.invokeOnCancellation {
                logStopReason()
                onWorkCancelled()
            }
            try {
                if (!ProxyService.isRunning) {
                    AppLogger.d("ProxyService is not running.")
                } else {
                    AppLogger.d("ProxyService is running.")
                }

                val action = requireNotNull(inputData.getString(GenericDownloader.Constants.ACTION_KEY))
                if (!restoreExecution(action)) {
                    completeWork(Result.success())
                    return@suspendCancellableCoroutine
                }
                val task = getTaskFromInput()
                val isFileRemove =
                    inputData.getString(GenericDownloader.Constants.IS_FILE_REMOVE_KEY)
                        .toString() == "true"
                val headers = restoredPayload?.headers ?: loadHeaders(task.mId)

                if (action.isBlank() || task.url == null) {
                    completeWork(Result.failure())
                    return@suspendCancellableCoroutine
                }

                handleAction(action, task, headers, isFileRemove)
            } catch (e: Exception) {
                AppLogger.e("Download initialization failed error=${e.javaClass.simpleName}")
                completeWork(Result.failure())
            }
        }.also {
            afterDone()
        }
    }

    private fun loadHeaders(taskId: String): Map<String, String> {
        val inpHeaders =
            GenericDownloader.getInstance()
                .loadHeadersStringFromSharedPreferences(applicationContext, taskId)
        return inpHeaders?.let {
            try {
                val decodedHeaders =
                    String(
                        Base64.decode(
                            GenericDownloader.getInstance().decompressString(it),
                            Base64.DEFAULT
                        ), Charsets.UTF_8
                    )

                val headersType = object : TypeToken<Map<String, String>>() {}.type
                Gson().fromJson<Map<String, String>>(decodedHeaders, headersType).orEmpty()
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid legacy download headers", e)
            }
        } ?: emptyMap()
    }

    open fun afterDone() {

    }

    /**
     * WorkManager 停止 Worker 时记录 stopReason。
     * CoroutineWorker.onStopped() 是 final，这里在 invokeOnCancellation 里读取。
     * 必须同步、轻量：不做数据库查询，也不启动异步任务（进程可能马上被回收）。
     */
    private fun logStopReason() {
        val taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY).orEmpty()
        val reasonCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            stopReason
        } else {
            STOP_REASON_UNAVAILABLE
        }
        AppLogger.d(
            "DOWNLOAD_WORKER_STOP: taskId=$taskId worker=${javaClass.simpleName} " +
                "attempt=$runAttemptCount stopReason=${stopReasonName(reasonCode)}($reasonCode) " +
                "sdkInt=${Build.VERSION.SDK_INT}"
        )
    }

    private fun stopReasonName(code: Int): String = when (code) {
        -256 -> "NOT_STOPPED"
        -512 -> "UNKNOWN"
        -128 -> "FOREGROUND_SERVICE_TIMEOUT"
        1 -> "CANCELLED_BY_APP"
        2 -> "PREEMPT"
        3 -> "TIMEOUT"
        4 -> "DEVICE_STATE"
        5 -> "CONSTRAINT_BATTERY_NOT_LOW"
        6 -> "CONSTRAINT_CHARGING"
        7 -> "CONSTRAINT_CONNECTIVITY"
        8 -> "CONSTRAINT_DEVICE_IDLE"
        9 -> "CONSTRAINT_STORAGE_NOT_LOW"
        10 -> "QUOTA"
        11 -> "BACKGROUND_RESTRICTION"
        12 -> "APP_STANDBY"
        13 -> "USER"
        14 -> "SYSTEM_PROCESSING"
        15 -> "ESTIMATED_APP_LAUNCH_TIME_CHANGED"
        else -> "UNAVAILABLE"
    }

    fun setDone() {
        finishing.set(true)
    }

    fun getDone(): Boolean {
        return finishing.get()
    }

    protected fun tryStartFinishing(): Boolean = finishing.compareAndSet(false, true)

    protected fun completeWork(result: Result): Boolean {
        finishing.set(true)
        if (!continuationCompleted.compareAndSet(false, true)) return false
        if (continuation.isActive) {
            continuation.resume(result)
        }
        return true
    }

    private fun setWorkContinuation(continuation: CancellableContinuation<Result>) {
        this.continuation = continuation
    }
}


class Progress(var currentBytes: Long, var totalBytes: Long) : Serializable {
    override fun toString(): String {
        return "Progress{currentBytes=$currentBytes, totalBytes=$totalBytes}"
    }
}
