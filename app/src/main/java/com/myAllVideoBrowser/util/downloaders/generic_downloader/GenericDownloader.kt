package com.myAllVideoBrowser.util.downloaders.generic_downloader

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.core.content.edit
import androidx.work.*
import com.myAllVideoBrowser.DLApplication
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.ContextUtils
import com.myAllVideoBrowser.util.downloaders.DownloadWorkReference
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater


abstract class GenericDownloader {
    companion object {
        private var instance: GenericDownloader? = null

        fun isWorkScheduled(context: Context, uniqueWorkName: String): Boolean {
            val workManager = WorkManager.getInstance(context)
            try {
                // This is a blocking call, but it's okay inside a worker's background thread.
                val workInfos = workManager.getWorkInfosForUniqueWork(uniqueWorkName)
                    .get(10, java.util.concurrent.TimeUnit.SECONDS)
                if (workInfos.isNullOrEmpty()) {
                    return false
                }
                // Check if any of the work info states is "active" (not finished, cancelled, or failed)
                return workInfos.any { !it.state.isFinished }
            } catch (e: Exception) {
                AppLogger.e("isWorkScheduled: Error checking work status for $uniqueWorkName", e)
                if (e is InterruptedException) Thread.currentThread().interrupt()
                throw java.io.IOException("Unable to inspect work state", e)
            }
        }

        fun getInstance(): GenericDownloader {
            if (instance == null) {
                instance = object : GenericDownloader() {
                    override fun getDownloadDataFromVideoInfo(videoInfo: VideoInfo): Data.Builder {
                        throw UnsupportedOperationException("getDownloadDataFromVideoInfo not implemented")
                    }

                    override fun getWorkRequest(id: String): OneTimeWorkRequest.Builder {
                        throw UnsupportedOperationException("getWorkRequest not implemented")
                    }
                }
            }

            return instance!!
        }
    }


    class Constants {
        companion object {
            const val ACTION_KEY = "ACTION_KEY"
            const val URL_KEY = "URL_KEY"
            const val FILENAME_KEY = "FILENAME_KEY"
            const val IS_FILE_REMOVE_KEY = "IS_FILE_REMOVE"
            const val TITLE_KEY = "TITLE_KEY"
            const val ORIGIN_KEY = "ORIGIN_KEY"
            const val TASK_ID_KEY = "TASK_ID"
            const val EXECUTION_TOKEN_KEY = "EXECUTION_TOKEN"
            const val EXECUTION_KEY = "EXECUTION_KEY"
            const val DURATION = "DURATION"
            const val IS_M3U8 = "IS_M3U8"
            const val IS_MPD = "IS_MPD"
            const val SELECTED_FORMAT_ID = "SELECTED_FORMAT_ID"
            const val IS_LIVE = "IS_LIVE"
            const val VIDEO_CODEC = "VIDEO_CODEC"
        }
    }

    class DownloaderActions {
        companion object {
            const val DOWNLOAD = "DOWNLOAD"
            const val PAUSE = "PAUSE"
            const val CANCEL = "CANCEL"
            const val RESUME = "RESUME"
            const val STOP_SAVE_ACTION = "STOP_SAVE_ACTION"
            const val RECOVER_FINALIZATION = "RECOVER_FINALIZATION"
        }
    }

    abstract fun getDownloadDataFromVideoInfo(videoInfo: VideoInfo): Data.Builder


    abstract fun getWorkRequest(id: String): OneTimeWorkRequest.Builder

    internal fun enqueueClaimed(context: Context, task: ProgressInfo, action: String) {
        require(task.executionToken.isNotBlank() && task.id == task.videoInfo.id)
        val data = getDownloadDataFromVideoInfo(task.videoInfo)
            .putString(Constants.EXECUTION_TOKEN_KEY, task.executionToken)
            .putString(Constants.ACTION_KEY, action)
            .build()
        val work = getWorkRequest(task.id)
            .addTag(DownloadWorkReference.executionTag(task.executionToken))
            .setInputData(data)
            .build()
        runWorkerTask(context, task.videoInfo, work)
    }

    open fun startDownload(context: Context, videoInfo: VideoInfo) {
        // Compatibility for callers holding only the video. Never start an unclaimed execution.
        val factory = (context.applicationContext as DLApplication).workerFactory
        val task = requireNotNull(factory.claimedTask(videoInfo.id)) { "No active download execution" }
        enqueueClaimed(context, task, DownloaderActions.DOWNLOAD)
    }

    open fun cancelDownload(context: Context, progressInfo: ProgressInfo, removeFile: Boolean) {
        val downloadWork = getWorkRequest(progressInfo.videoInfo.id)
        val downloaderData = DownloadWorkReference.control(progressInfo, DownloaderActions.CANCEL)
        downloaderData.putString(Constants.IS_FILE_REMOVE_KEY, removeFile.toString())
        downloadWork.setInputData(downloaderData.build())

        runWorkerTask(
            context,
            progressInfo.videoInfo,
            downloadWork.build()
        )
    }

    open fun pauseDownload(context: Context, progressInfo: ProgressInfo) {
        val downloadWork = getWorkRequest(progressInfo.videoInfo.id)

        val downloaderData = DownloadWorkReference.control(progressInfo, DownloaderActions.PAUSE)
        downloadWork.setInputData(downloaderData.build())

        runWorkerTask(
            context,
            progressInfo.videoInfo,
            downloadWork.build()
        )
    }

    open fun resumeDownload(context: Context, progressInfo: ProgressInfo) {
        enqueueClaimed(context, progressInfo, DownloaderActions.RESUME)
    }

    fun saveStringToSharedPreferences(
        context: Context,
        workId: String?,
        headersString: String
    ) {
        if (workId == null) {
            return
        }
        getDownloaderPreferences(context).edit {
            putString(workId, headersString)
        }
        AppLogger.d("saveHeadersStringToSharedPreferences  $workId")
    }

    fun loadHeadersStringFromSharedPreferences(context: Context, workId: String?): String? {
        AppLogger.d("loadHeadersStringFromSharedPreferences  $workId")

        if (workId == null) {
            return null
        }

        return getDownloaderPreferences(context).getString(
            workId,
            null
        )
    }

    fun deleteHeadersStringFromSharedPreferences(context: Context, workId: String?) {
        if (workId == null) {
            return
        }

        getDownloaderPreferences(context).edit {
            remove(workId)
        }
        AppLogger.d("deleteHeadersStringFromSharedPreferences  $workId")
    }

    fun compressString(text: String): String {
        val deflater = Deflater()
        try {
            deflater.setInput(text.toByteArray(Charsets.UTF_8))
            deflater.finish()
            val buffer = ByteArray(4096)
            val output = ByteArrayOutputStream()
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                output.write(buffer, 0, count)
            }
            return Base64.encodeToString(output.toByteArray(), Base64.DEFAULT)
        } finally {
            deflater.end()
        }
    }

    fun decompressString(compressedText: String): String {
        val inflater = Inflater()
        try {
            inflater.setInput(Base64.decode(compressedText, Base64.DEFAULT))
            val buffer = ByteArray(4096)
            val output = ByteArrayOutputStream()
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                require(count > 0 || inflater.finished()) { "Incomplete legacy download input" }
                require(output.size() + count <= 4 * 1024 * 1024) { "Legacy download input too large" }
                output.write(buffer, 0, count)
            }
            return output.toString(Charsets.UTF_8.name())
        } finally {
            inflater.end()
        }
    }

    open fun runWorkerTask(context: Context, info: VideoInfo, taskData: OneTimeWorkRequest) {
        val op = WorkManager.getInstance(ContextUtils.getApplicationContext())
            .cancelAllWorkByTag(info.id)
        try {
            op.result.get()
        } catch (e: Throwable) {
            AppLogger.e("GenericDownloader: cancelAllWork failed for ${info.id}", e)
        } finally {
            WorkManager.getInstance(context).enqueueUniqueWork(
                info.id, ExistingWorkPolicy.REPLACE, taskData
            )
        }
    }

    private fun getDownloaderPreferences(context: Context): SharedPreferences {
        return context
            .getSharedPreferences("custom_downloader", Context.MODE_PRIVATE)
    }

}
