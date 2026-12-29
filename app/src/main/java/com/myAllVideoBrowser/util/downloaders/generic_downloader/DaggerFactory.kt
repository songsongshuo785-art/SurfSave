package com.myAllVideoBrowser.util.downloaders.generic_downloader

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.myAllVideoBrowser.contentblock.ContentBlockManager
import com.myAllVideoBrowser.contentblock.ContentBlockUpdateWorker
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.repository.ProgressRepository
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.NotificationsHelper
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.downloaders.DownloadQueueManager
import com.myAllVideoBrowser.util.downloaders.DownloadTaskLogger
import com.myAllVideoBrowser.util.downloaders.DownloadWorkReference
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.GenericDownloadWorker
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.GenericDownloadWorkerWrapper
import com.myAllVideoBrowser.util.proxy_utils.CustomProxyController
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import javax.inject.Inject


class DaggerWorkerFactory @Inject constructor(
    private val progress: ProgressRepository,
    private val fileUtil: FileUtil,
    private val notificationsHelper: NotificationsHelper,
    private val proxyController: CustomProxyController,
    private val okHttpProxyClient: OkHttpProxyClient,
    private val sharedPrefHelper: SharedPrefHelper,
    private val downloadQueueManager: DownloadQueueManager,
    private val downloadTaskLogger: DownloadTaskLogger,
    private val contentBlockManager: ContentBlockManager
) : WorkerFactory() {

    internal fun claimedTask(id: String): ProgressInfo? =
        progress.getProgressInfoById(id)?.takeIf(DownloadWorkReference::isActive)

    override fun createWorker(
        appContext: Context, workerClassName: String, workerParameters: WorkerParameters
    ): CoroutineWorker? {

        if (workerClassName == ContentBlockUpdateWorker::class.java.name) {
            return ContentBlockUpdateWorker(appContext, workerParameters).apply {
                manager = contentBlockManager
            }
        }

        val workerKlass =
            Class.forName(workerClassName).asSubclass(GenericDownloadWorker::class.java)
        val constructor =
            workerKlass.getDeclaredConstructor(Context::class.java, WorkerParameters::class.java)
        val instance = constructor.newInstance(appContext, workerParameters)

        when (instance) {
            is GenericDownloadWorkerWrapper -> {
                instance.sharedPrefHelper = sharedPrefHelper
                instance.progressRepository = progress
                instance.fileUtil = fileUtil
                instance.notificationsHelper = notificationsHelper
                instance.proxyController = proxyController
                instance.proxyOkHttpClient = okHttpProxyClient
                instance.downloadQueueManager = downloadQueueManager
                instance.downloadTaskLogger = downloadTaskLogger
            }
        }

        return instance
    }
}
