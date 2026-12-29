package com.myAllVideoBrowser.util.downloaders.super_x_downloader

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.downloaders.DownloadEngineKind
import com.myAllVideoBrowser.util.downloaders.DownloadWorkReference
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import java.util.concurrent.TimeUnit

object SuperXDownloader : GenericDownloader() {

    fun runWorkerTask(
        context: Context,
        info: VideoInfo,
        taskData: OneTimeWorkRequest,
        action: String
    ) {
        if (action == DownloaderActions.PAUSE) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                info.id + DownloaderActions.PAUSE, ExistingWorkPolicy.APPEND_OR_REPLACE, taskData
            )
            return
        }

        if (action == DownloaderActions.CANCEL) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                info.id + DownloaderActions.CANCEL, ExistingWorkPolicy.APPEND_OR_REPLACE, taskData
            )
            return
        }

        if (action == DownloaderActions.STOP_SAVE_ACTION) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                info.id + DownloaderActions.STOP_SAVE_ACTION,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                taskData
            )
            return
        }
    }

    fun stopAndSaveDownload(context: Context, progressInfo: ProgressInfo) {
        val downloadWork = getWorkRequest(progressInfo.videoInfo.id)
        val downloaderData = DownloadWorkReference.control(progressInfo, DownloaderActions.STOP_SAVE_ACTION)
        downloadWork.setInputData(downloaderData.build())

        runWorkerTask(
            context,
            progressInfo.videoInfo,
            downloadWork.build(),
            DownloaderActions.STOP_SAVE_ACTION
        )
    }

    override fun cancelDownload(context: Context, progressInfo: ProgressInfo, removeFile: Boolean) {
        val downloadWork = getWorkRequest(progressInfo.videoInfo.id)
        val downloaderData = DownloadWorkReference.control(progressInfo, DownloaderActions.CANCEL)
        downloaderData.putString(Constants.IS_FILE_REMOVE_KEY, removeFile.toString())
        downloadWork.setInputData(downloaderData.build())

        runWorkerTask(
            context,
            progressInfo.videoInfo,
            downloadWork.build(), DownloaderActions.CANCEL
        )
    }

    override fun pauseDownload(context: Context, progressInfo: ProgressInfo) {
        val downloadWork = getWorkRequest(progressInfo.videoInfo.id)

        val downloaderData = DownloadWorkReference.control(progressInfo, DownloaderActions.PAUSE)
        downloadWork.setInputData(downloaderData.build())

        runWorkerTask(
            context,
            progressInfo.videoInfo,
            downloadWork.build(), DownloaderActions.PAUSE
        )
    }

    override fun getDownloadDataFromVideoInfo(videoInfo: VideoInfo): Data.Builder {
        DownloadWorkReference.resolve(videoInfo, DownloadEngineKind.SUPERX)
        return DownloadWorkReference.create(videoInfo.id, "")
    }

    override fun getWorkRequest(id: String): OneTimeWorkRequest.Builder {
        return OneTimeWorkRequest.Builder(SuperXDownloaderWorker::class.java)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
            .addTag(id)
    }
}
