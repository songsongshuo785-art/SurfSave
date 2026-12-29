package com.myAllVideoBrowser.util.preferences

import android.content.SharedPreferences
import androidx.core.content.edit
import com.myAllVideoBrowser.util.DownloadFilenameTemplate
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.SharedPrefHelper.Companion.REGULAR_THREAD_COUNT
import com.myAllVideoBrowser.util.storage.StoragePreferences
import com.myAllVideoBrowser.util.storage.StorageSelection

    private const val IS_EXTERNAL_USE = "IS_EXTERNAL_USE"
    private const val IS_APP_DIR_USE = "IS_APP_DIR_USE"
    private const val M3U8_THREAD_COUNT = "M3U8_THREAD_COUNT"
    private const val MAX_CONCURRENT_DOWNLOADS = "MAX_CONCURRENT_DOWNLOADS"
    private const val IS_FORCE_STREAM_DOWNLOAD = "IS_FORCE_STREAM_DOWNLOAD"
    private const val IS_PROCESS_DOWNLOAD_FFMPEG = "IS_PROCESS_DOWNLOAD_FFMPEG"
    private const val IS_PROCESS_ONLY_LIVE_DOWNLOAD_FFMPEG =
        "IS_PROCESS_ONLY_LIVE_DOWNLOAD_FFMPEG"
    private const val IS_INTERRUPT_INTERCEPTED_RESOURCES =
        "IS_INTERRUPT_INTERCEPTED_RESOURCES"
    private const val DOWNLOAD_FILENAME_TEMPLATE = "DOWNLOAD_FILENAME_TEMPLATE"

internal class DownloadPreferences(
    private val sharedPreferences: SharedPreferences
) : StoragePreferences {
    override fun readStorage(): StorageSelection {
        val values = sharedPreferences.all
        return StorageSelection(
            external = values[IS_EXTERNAL_USE] as Boolean? ?: FileUtil.isExternalStorageWritable(),
            appDirectory = values[IS_APP_DIR_USE] as Boolean? ?: false
        )
    }

    override fun writeStorage(selection: StorageSelection) {
        sharedPreferences.edit {
            putBoolean(IS_EXTERNAL_USE, selection.external)
            putBoolean(IS_APP_DIR_USE, selection.appDirectory)
        }
    }

    fun getIsExternalUse(): Boolean {
        val defIsExternal = FileUtil.isExternalStorageWritable()

        return sharedPreferences.getBoolean(IS_EXTERNAL_USE, defIsExternal)
    }

    fun setIsExternalUse(isExternalUse: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_EXTERNAL_USE, isExternalUse)
        }
    }

    fun getIsAppDirUse(): Boolean {
        return sharedPreferences.getBoolean(IS_APP_DIR_USE, false)
    }

    fun setIsAppDirUse(isAppDirUse: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_APP_DIR_USE, isAppDirUse)
        }
    }

    fun getRegularDownloaderThreadCount(): Int {
        return maxOf(1, sharedPreferences.getInt(REGULAR_THREAD_COUNT, 1))
    }

    fun setRegularDownloaderThreadCount(count: Int) {
        sharedPreferences.edit {
            putInt(REGULAR_THREAD_COUNT, count)
        }
    }

    fun getM3u8DownloaderThreadCount(): Int {
        return maxOf(1, sharedPreferences.getInt(M3U8_THREAD_COUNT, 3)) // means 4
    }

    fun setM3u8DownloaderThreadCount(count: Int) {
        sharedPreferences.edit {
            putInt(M3U8_THREAD_COUNT, count)
        }
    }

    fun getMaxConcurrentDownloads(): Int {
        return sharedPreferences.getInt(MAX_CONCURRENT_DOWNLOADS, 2).coerceIn(1, 5)
    }

    fun setMaxConcurrentDownloads(count: Int) {
        sharedPreferences.edit {
            putInt(MAX_CONCURRENT_DOWNLOADS, count.coerceIn(1, 5))
        }
    }

    fun getIsForceStreamDownload(): Boolean {
        return sharedPreferences.getBoolean(IS_FORCE_STREAM_DOWNLOAD, false)
    }

    fun setIsForceStreamDownload(isForce: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_FORCE_STREAM_DOWNLOAD, isForce)
        }
    }

    fun getIsProcessDownloadFfmpeg(): Boolean {
        return sharedPreferences.getBoolean(IS_PROCESS_DOWNLOAD_FFMPEG, false)
    }

    fun setIsProcessDownloadFfmpeg(isProcessFfmpeg: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_PROCESS_DOWNLOAD_FFMPEG, isProcessFfmpeg)
        }
    }

    fun getIsProcessOnlyLiveDownloadFfmpeg(): Boolean {
        return sharedPreferences.getBoolean(IS_PROCESS_ONLY_LIVE_DOWNLOAD_FFMPEG, true)
    }

    fun setIsProcessOnlyLiveDownloadFfmpeg(isProcessFfmpeg: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_PROCESS_ONLY_LIVE_DOWNLOAD_FFMPEG, isProcessFfmpeg)
        }
    }

    fun setIsInterruptInterceptedResources(isTurnedOn: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_INTERRUPT_INTERCEPTED_RESOURCES, isTurnedOn)
        }
    }

    fun getIsInterruptInterceptedResources(): Boolean {
        return sharedPreferences.getBoolean(IS_INTERRUPT_INTERCEPTED_RESOURCES, false)
    }

    fun setDownloadFilenameTemplate(template: String) {
        sharedPreferences.edit {
            putString(
                DOWNLOAD_FILENAME_TEMPLATE,
                template.ifBlank { DownloadFilenameTemplate.DEFAULT_TEMPLATE }
            )
        }
    }

    fun getDownloadFilenameTemplate(): String {
        return sharedPreferences.getString(
            DOWNLOAD_FILENAME_TEMPLATE,
            DownloadFilenameTemplate.DEFAULT_TEMPLATE
        )?.ifBlank { DownloadFilenameTemplate.DEFAULT_TEMPLATE }
            ?: DownloadFilenameTemplate.DEFAULT_TEMPLATE
    }
}
