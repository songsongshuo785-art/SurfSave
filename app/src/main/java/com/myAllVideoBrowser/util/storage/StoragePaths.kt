package com.myAllVideoBrowser.util.storage

import android.content.Context
import android.os.Environment
import com.myAllVideoBrowser.util.FileUtil.Companion.FOLDER_NAME
import com.myAllVideoBrowser.util.FileUtil.Companion.TMP_DATA_FOLDER_NAME
import java.io.File

/** Directory identities used by both current storage and the legacy migration. */
internal object StoragePaths {
    val publicDownloadsDir: File
        get() = File(legacyPublicDownloadsDir, FOLDER_NAME)

    val legacyPublicDownloadsDir: File
        get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    fun isManagedPublicFile(file: File): Boolean {
        return file.parentFile?.let { parent ->
            runCatching { parent.canonicalFile == publicDownloadsDir.canonicalFile }
                .getOrDefault(false)
        } == true
    }

    fun isLegacyPublicFile(file: File): Boolean {
        return file.parentFile?.let { parent ->
            runCatching { parent.canonicalFile == legacyPublicDownloadsDir.canonicalFile }
                .getOrDefault(false)
        } == true
    }

    fun isSharedPublicFile(file: File): Boolean {
        return isManagedPublicFile(file) || isLegacyPublicFile(file)
    }

    fun getTmpDataDir(context: Context, isExternal: Boolean): File {
        val file = getNamedTmpDataDir(context, isExternal, TMP_DATA_FOLDER_NAME)
        if (!file.exists()) {
            file.mkdirs()
        }

        return file
    }

    fun getPrivateDownloadsDir(context: Context, isExternal: Boolean): File {
        return getPrivateNamedDir(context, isExternal, FOLDER_NAME)
    }

    fun getPrivateNamedDir(context: Context, isExternal: Boolean, folderName: String): File {
        val path = if (isExternal) {
            "${context.getExternalFilesDir(null)}/$folderName"
        } else {
            "${context.filesDir.absolutePath}/$folderName"
        }

        return File(path)
    }

    fun getNamedTmpDataDir(context: Context, isExternal: Boolean, folderName: String): File =
        getPrivateNamedDir(context, isExternal, folderName)
}
