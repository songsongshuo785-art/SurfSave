package com.myAllVideoBrowser.util.downloaders.generic_downloader.workers

import android.content.Context
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.NotificationsHelper
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.downloaders.DownloadExecutionWriter
import com.myAllVideoBrowser.util.downloaders.DownloadPublication
import com.myAllVideoBrowser.util.downloaders.DownloadQueueManager
import com.myAllVideoBrowser.util.downloaders.DownloadTaskLogger
import com.myAllVideoBrowser.util.downloaders.clearTaskDirectory
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.proxy_utils.CustomProxyController
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import io.reactivex.rxjava3.disposables.Disposable
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

abstract class GenericDownloadWorkerWrapper(
    appContext: Context, workerParams: WorkerParameters
) : GenericDownloadWorker(appContext, workerParams) {
    @Inject
    lateinit var fileUtil: FileUtil

    @Inject
    lateinit var notificationsHelper: NotificationsHelper

    @Inject
    lateinit var proxyController: CustomProxyController

    @Inject
    lateinit var proxyOkHttpClient: OkHttpProxyClient

    @Inject
    lateinit var sharedPrefHelper: SharedPrefHelper

    @Inject
    lateinit var downloadQueueManager: DownloadQueueManager

    @Inject
    lateinit var downloadTaskLogger: DownloadTaskLogger

    private var disposable: Disposable? = null

    internal var execution: DownloadExecutionWriter? = null
        private set
    private var attached = false

    internal override fun onExecutionRestored(task: ProgressInfo, downloading: Boolean) {
        val writer = DownloadExecutionWriter(
            progressRepository, task, task.logPath.ifBlank { downloadTaskLogger.logPath(task.id) }
        )
        execution = writer
        // Stop-and-save controls can coexist with the actual download. They never displace it.
        attached = downloading
        if (downloading) downloadQueueManager.writers.attach(writer)
    }

    internal override fun recoverRedispatchedPublication(task: ProgressInfo) {
        downloadQueueManager.recoverRedispatchedPublication(task)
    }

    internal override fun releaseExecution() {
        val writer = execution ?: return
        if (attached) downloadQueueManager.writers.detach(writer) else writer.close()
    }

    internal override fun initializationFailed(error: Throwable) {
        val writer = execution ?: return
        val message = "Download initialization failed (${error.javaClass.simpleName})"
        if (writer.finish(VideoTaskState.ERROR, message)) {
            downloadTaskLogger.error(writer.id, message)
            downloadQueueManager.onExecutionCommitted()
        }
    }

    internal fun commitTerminal(
        item: VideoTaskItem, published: DownloadPublication.Published? = null
    ): Boolean {
        val writer = execution ?: return false
        val info = when (item.taskState) {
            VideoTaskState.SUCCESS -> item.lineInfo.orEmpty().ifBlank { "Success" }
            VideoTaskState.PAUSE -> "Paused"
            VideoTaskState.CANCELED -> "Canceled"
            else -> item.errorMessage.orEmpty().ifBlank { "Download failed" }
        }
        if (!writer.finish(item.taskState, info, published?.uri.orEmpty(), published?.size ?: 0)) {
            return false
        }
        try {
            if (published != null && !clearTaskDirectory(fileUtil.tmpDir, writer.id, published.source)) {
                downloadTaskLogger.warn(writer.id, "Retained unverified temporary files")
            }
            if (item.taskState == VideoTaskState.ERROR || item.taskState == VideoTaskState.ENOSPC) {
                downloadTaskLogger.error(writer.id, "Download failed: $info")
            } else {
                downloadTaskLogger.info(writer.id, "Download finished with state ${item.taskState}")
            }
            notifyCommitted(item)
        } catch (effect: Exception) {
            downloadTaskLogger.warn(writer.id, "Terminal side effect failed: ${effect.javaClass.simpleName}")
        } finally {
            downloadQueueManager.onExecutionCommitted()
        }
        return true
    }

    private fun notifyCommitted(item: VideoTaskItem) {
        val writer = requireNotNull(execution)
        val taskId = writer.id
        val token = writer.token
        val status = item.taskState
        val notification = notificationsHelper.createNotificationBuilder(item)
        showNotificationFinal(notification.first, notification.second, taskId, token, status)
    }

    private val finalNotificationDelay = 2000L

    fun showNotificationFinal(
        id: Int, notification: NotificationCompat.Builder,
        taskId: String? = execution?.id, token: String? = execution?.token, status: Int? = null
    ) {
        val repository = progressRepository
        val notifier = notificationsHelper
        val delayMillis = finalNotificationDelay
        // Delivery is intentionally later than Worker completion. Re-check ownership off main.
        CoroutineScope(Dispatchers.IO).launch {
            delay(delayMillis)
            try {
                if (taskId != null) {
                    val row = repository.getProgressInfoById(taskId) ?: return@launch
                    if (row.executionToken != token || status != null && row.downloadStatus != status) return@launch
                }
                withContext(Dispatchers.Main) { notifier.showNotification(Pair(id, notification)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLogger.e("Download notification failed error=${error.javaClass.simpleName}")
            }
        }
    }

    fun showLongRunningNotificationAsync(id: Int, notification: NotificationCompat.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setForegroundAsync(
                ForegroundInfo(
                    id, // taskId.hashcode()
                    notification.build(), FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            )
        } else {
            setForegroundAsync(
                ForegroundInfo(
                    id, // taskId.hashcode()
                    notification.build()
                )
            )
        }
    }

    override fun handleAction(
        action: String, task: VideoTaskItem, headers: Map<String, String>, isFileRemove: Boolean
    ) {
        when (action) {
            GenericDownloader.DownloaderActions.DOWNLOAD -> {
                throw UnsupportedOperationException("Download action is not implemented")
            }

            GenericDownloader.DownloaderActions.CANCEL -> {
                throw UnsupportedOperationException("Download action is not implemented")
            }

            GenericDownloader.DownloaderActions.PAUSE -> {
                throw UnsupportedOperationException("Download action is not implemented")
            }

            GenericDownloader.DownloaderActions.RESUME -> {
                throw UnsupportedOperationException("Resume action is not implemented")
            }
        }
    }

    override fun finishWork(item: VideoTaskItem?) {
        setDone()
        disposable?.dispose()
    }
}
