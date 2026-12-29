package com.myAllVideoBrowser.util.storage

import android.content.Context
import android.os.Build
import com.myAllVideoBrowser.util.ContextUtils
import com.myAllVideoBrowser.util.FileUtil.Companion.FOLDER_NAME
import com.myAllVideoBrowser.util.FileUtil.Companion.getFreeDiskSpace
import com.myAllVideoBrowser.util.FileUtil.Companion.isExternalStorageWritable
import com.myAllVideoBrowser.util.storage.StoragePaths.getTmpDataDir
import com.myAllVideoBrowser.util.storage.StoragePaths.publicDownloadsDir
import java.io.File

/** Read one selection per decision, even if preferences change during filesystem I/O. */
internal class DownloadDirectories(
    private val downloadStorage: DownloadStorage,
    private val context: () -> Context = { ContextUtils.getApplicationContext() }
) {
    private val minimumFreeBytes = 10 * 1024 * 1024

    val folderDir: File
        get() = folderFor(downloadStorage.selection)

    val tmpDir: File
        get() {
            val selection = downloadStorage.selection
            return getTmpDataDir(context(), selection.external)
        }

    private fun folderFor(selection: StorageSelection): File = when {
        selection.isPublic -> publicDownloadsDir
        selection.external -> File(context().getExternalFilesDir(null), FOLDER_NAME)
        else -> File(context().filesDir, FOLDER_NAME)
    }

    fun isFreeSpaceAvailable(): Boolean {
        var probe: File? = folderDir
        while (probe != null && !probe.exists()) {
            probe = probe.parentFile
        }
        return probe != null && getFreeDiskSpace(probe) > minimumFreeBytes
    }

    fun ensureDownloadDestination(): Boolean {
        val selection = downloadStorage.selection
        if (selection.isPublic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return isExternalStorageWritable()
        }
        val folder = folderFor(selection)
        return folder.exists() || folder.mkdirs()
    }

    fun ensurePublicDownloadDestination(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            isExternalStorageWritable()
        } else {
            publicDownloadsDir.exists() || publicDownloadsDir.mkdirs()
        }
    }
}
