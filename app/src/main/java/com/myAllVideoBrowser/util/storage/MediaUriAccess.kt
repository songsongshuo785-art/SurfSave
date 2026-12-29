package com.myAllVideoBrowser.util.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.net.toFile
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.ContentLengthResolver
import com.myAllVideoBrowser.util.FileUtil.UriExistence
import java.io.File
import java.io.FileNotFoundException

/** File and content URI I/O. Unknown provider state is distinct from a missing row. */
internal object MediaUriAccess {
    fun queryDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file" || uri.scheme == null) {
            return uri.path?.let(::File)?.name
        }
        return queryStringColumn(context.contentResolver, uri, OpenableColumns.DISPLAY_NAME)
    }

    fun queryStringColumn(
        contentResolver: ContentResolver,
        uri: Uri,
        column: String
    ): String? {
        return contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val index = cursor.getColumnIndex(column)
            if (index < 0 || cursor.isNull(index)) null else cursor.getString(index)
        }
    }

    fun isUriExists(context: Context, uri: Uri): Boolean {
        return uriExistence(context, uri) == UriExistence.Exists
    }

    fun isUriDefinitelyAbsent(context: Context, uri: Uri): Boolean {
        return uriExistence(context, uri) == UriExistence.NotFound
    }

    fun uriExistence(context: Context, uri: Uri): UriExistence {
        if (uri.scheme == "file" || uri.scheme == null) {
            val path = uri.path ?: return UriExistence.Unknown("File URI has no path")
            return if (File(path).exists()) UriExistence.Exists else UriExistence.NotFound
        }
        if (uri.scheme != "content") {
            return UriExistence.Unknown("Unsupported URI scheme: ${uri.scheme}")
        }

        return try {
            val cursor = context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )
            if (cursor == null) {
                probeContentDescriptor(context, uri)
            } else {
                cursor.use {
                    if (it.moveToFirst()) UriExistence.Exists else UriExistence.NotFound
                }
            }
        } catch (_: FileNotFoundException) {
            UriExistence.NotFound
        } catch (error: SecurityException) {
            UriExistence.Unknown(error.message ?: "URI access denied")
        } catch (error: Throwable) {
            AppLogger.w("URI query failed for $uri: ${error.message}")
            probeContentDescriptor(context, uri)
        }
    }

    private fun probeContentDescriptor(context: Context, uri: Uri): UriExistence {
        return try {
            val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
                ?: return UriExistence.Unknown("Content provider returned no descriptor")
            descriptor.use { UriExistence.Exists }
        } catch (_: FileNotFoundException) {
            UriExistence.NotFound
        } catch (error: SecurityException) {
            UriExistence.Unknown(error.message ?: "URI access denied")
        } catch (error: Throwable) {
            UriExistence.Unknown(error.message ?: "Unable to verify URI existence")
        }
    }

    fun getContentLength(context: Context, uri: Uri): Long {
        return if (isFileApiSupportedByUri(context, uri)) {
            uri.toFile().length()
        } else {
            ContentLengthResolver.resolve(context, uri).length ?: -1L
        }
    }

    fun isFileApiSupportedByUri(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "file") return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        val file = uri.path?.let(::File) ?: return false
        return isDescendantOf(file, context.filesDir) ||
            context.getExternalFilesDir(null)?.let { isDescendantOf(file, it) } == true
    }

    private fun isDescendantOf(file: File, root: File): Boolean {
        return runCatching {
            val canonicalFile = file.canonicalFile
            val canonicalRoot = root.canonicalFile
            val rootPath = canonicalRoot.path
            val rootPrefix = if (rootPath.endsWith(File.separator)) {
                rootPath
            } else {
                rootPath + File.separator
            }
            canonicalFile == canonicalRoot || canonicalFile.path.startsWith(rootPrefix)
        }.getOrDefault(false)
    }

    fun openSourceInputStream(context: Context, uri: Uri) = when (uri.scheme) {
        "file", null -> File(uri.path ?: throw FileNotFoundException("Source path is missing"))
            .inputStream()
        "content" -> context.contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException("Unable to open source URI")
        else -> throw FileNotFoundException("Unsupported source URI scheme: ${uri.scheme}")
    }

    fun deleteSourceAndVerify(context: Context, uri: Uri): UriExistence {
        try {
            when {
                uri.scheme == "file" || uri.scheme == null -> {
                    val file = File(uri.path ?: return UriExistence.Unknown("Source path is missing"))
                    if (!file.delete() && file.exists()) return UriExistence.Exists
                }
                DocumentsContract.isDocumentUri(context, uri) -> {
                    if (!DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                        return uriExistence(context, uri)
                    }
                }
                uri.scheme == "content" -> {
                    if (context.contentResolver.delete(uri, null, null) != 1) {
                        return uriExistence(context, uri)
                    }
                }
                else -> return UriExistence.Unknown("Unsupported source URI scheme: ${uri.scheme}")
            }
        } catch (error: Throwable) {
            return UriExistence.Unknown(error.message ?: "Source deletion failed")
        }
        return uriExistence(context, uri)
    }
}
