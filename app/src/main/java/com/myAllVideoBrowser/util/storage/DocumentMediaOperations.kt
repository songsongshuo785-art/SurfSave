package com.myAllVideoBrowser.util.storage

import android.app.RecoverableSecurityException
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.net.toFile
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FileUtil.DeleteMediaResult
import com.myAllVideoBrowser.util.FileUtil.RenameMediaResult
import com.myAllVideoBrowser.util.FileUtil.UriExistence
import com.myAllVideoBrowser.util.storage.MediaCatalog.findMediaStoreContentUri
import com.myAllVideoBrowser.util.storage.MediaCatalog.hasMediaStoreNameAtPath
import com.myAllVideoBrowser.util.storage.MediaCatalog.sanitizeDisplayName
import com.myAllVideoBrowser.util.storage.MediaCatalog.visiblePublicRelativePaths
import com.myAllVideoBrowser.util.storage.MediaFileOperations.renameWithLock
import com.myAllVideoBrowser.util.storage.MediaUriAccess.isFileApiSupportedByUri
import com.myAllVideoBrowser.util.storage.MediaUriAccess.isUriDefinitelyAbsent
import com.myAllVideoBrowser.util.storage.MediaUriAccess.queryDisplayName
import com.myAllVideoBrowser.util.storage.MediaUriAccess.queryStringColumn
import com.myAllVideoBrowser.util.storage.MediaUriAccess.uriExistence
import java.io.File

/** Document and MediaStore authorization results are returned to the caller for user interaction. */
internal object DocumentMediaOperations {
    fun renameMedia(context: Context, from: Uri, newName: String): RenameMediaResult {
        if (newName.isBlank()) return RenameMediaResult.Invalid
        return try {
            when (val existence = uriExistence(context, from)) {
                UriExistence.Exists -> Unit
                UriExistence.NotFound -> return RenameMediaResult.Failed("Media not found")
                is UriExistence.Unknown -> return RenameMediaResult.Failed(existence.reason)
            }
            val currentName = queryDisplayName(context, from)
                ?: return RenameMediaResult.Failed("Unable to read the current media name")
            val cleanedFileName = sanitizeDisplayName(
                requestedName = newName,
                forcedExtension = currentName.substringAfterLast('.', "")
            )
            if (cleanedFileName == currentName) {
                return RenameMediaResult.Success(currentName, from)
            }
            if (mediaNameExistsBeside(context, from, cleanedFileName)) {
                return RenameMediaResult.AlreadyExists
            }

            if (isFileApiSupportedByUri(context, from)) {
                val fromFile = from.toFile()
                val toFile = File(fromFile.parentFile, cleanedFileName)
                if (toFile.exists()) {
                    return RenameMediaResult.AlreadyExists
                }
                val renamed = renameWithLock(fromFile, toFile)
                return if (
                    renamed && !fromFile.exists() && toFile.isFile && toFile.name == cleanedFileName
                ) {
                    RenameMediaResult.Success(toFile.name, Uri.fromFile(toFile))
                } else {
                    RenameMediaResult.Failed("File rename did not reach the requested final state")
                }
            }

            if (DocumentsContract.isDocumentUri(context, from)) {
                val renamedUri = DocumentsContract.renameDocument(
                    context.contentResolver,
                    from,
                    cleanedFileName
                ) ?: return RenameMediaResult.Failed("Document provider rejected the rename")
                return if (queryDisplayName(context, renamedUri) == cleanedFileName) {
                    RenameMediaResult.Success(cleanedFileName, renamedUri)
                } else {
                    RenameMediaResult.Failed("Document name was not updated")
                }
            }

            val contentUri = findMediaStoreContentUri(context, from)
                ?: return RenameMediaResult.Failed("MediaStore item was not found")
            val updated = context.contentResolver.update(
                contentUri,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, cleanedFileName)
                },
                null,
                null
            )
            if (updated == 1 && queryDisplayName(context, contentUri) == cleanedFileName) {
                RenameMediaResult.Success(cleanedFileName, contentUri)
            } else {
                RenameMediaResult.Failed("MediaStore update did not reach the requested name")
            }
        } catch (error: SecurityException) {
            val contentUri = findMediaStoreContentUri(context, from) ?: from
            resolveRenameAuth(context, contentUri, newName, error)
        } catch (error: Throwable) {
            AppLogger.e("renameMedia failed for $from", error)
            RenameMediaResult.Failed(error.message ?: "Media rename failed")
        }
    }

    private fun resolveRenameAuth(
        context: Context,
        contentUri: Uri,
        requestedName: String,
        error: SecurityException
    ): RenameMediaResult {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                contentUri.authority == MediaStore.AUTHORITY -> RenameMediaResult.NeedsAuth(
                MediaStore.createWriteRequest(
                    context.contentResolver,
                    arrayListOf(contentUri)
                ).intentSender,
                contentUri,
                requestedName
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && error is RecoverableSecurityException ->
                RenameMediaResult.NeedsAuth(
                    error.userAction.actionIntent.intentSender,
                    contentUri,
                    requestedName
                )
            else -> RenameMediaResult.Failed(
                error.message ?: "Write authorization is unavailable"
            )
        }
    }

    private fun mediaNameExistsBeside(context: Context, uri: Uri, displayName: String): Boolean {
        if (DocumentsContract.isDocumentUri(context, uri)) return false
        if (isFileApiSupportedByUri(context, uri)) {
            val source = uri.toFile()
            return File(source.parentFile, displayName).exists()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val contentUri = findMediaStoreContentUri(context, uri) ?: return false
        val relativePath = queryStringColumn(
            context.contentResolver,
            contentUri,
            MediaStore.MediaColumns.RELATIVE_PATH
        ) ?: return false
        if (relativePath !in visiblePublicRelativePaths()) return false
        return hasMediaStoreNameAtPath(
            context.contentResolver,
            displayName,
            relativePath,
            contentUri
        )
    }

    /**
     * 删除指定 uri 的媒体文件，返回结构化结果。
     * - File.delete 能删（私有目录 / 非 Q 公共目录）→ Success
     * - File.delete 删不掉 → 查 MediaStore 拿 content Uri 再 contentResolver.delete：
     *   Android 11+ 需授权时返回 NeedsAuth(createDeleteRequest 的 IntentSender)，交 Fragment 弹系统确认；
     *   其他失败 → Failed
     */
    fun deleteMedia(context: Context, uri: Uri): DeleteMediaResult {
        return try {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                return try {
                    val deleted = DocumentsContract.deleteDocument(context.contentResolver, uri)
                    if (deleted && isUriDefinitelyAbsent(context, uri)) {
                        DeleteMediaResult.Success
                    } else {
                        DeleteMediaResult.Failed
                    }
                } catch (error: SecurityException) {
                    resolveDeleteAuth(context, uri, error)
                }
            }

            val operationUri = if (isFileApiSupportedByUri(context, uri)) {
                uri
            } else {
                findMediaStoreContentUri(context, uri) ?: run {
                    AppLogger.d("deleteMedia: no MediaStore mapping for $uri")
                    return DeleteMediaResult.Failed
                }
            }
            if (uriExistence(context, operationUri) != UriExistence.Exists) {
                AppLogger.d("deleteMedia: URI is not definitely present: $operationUri")
                return DeleteMediaResult.Failed
            }
            if (operationUri.scheme == "file") {
                val file = operationUri.toFile()
                return if (file.delete() && isUriDefinitelyAbsent(context, operationUri)) {
                    DeleteMediaResult.Success
                } else {
                    DeleteMediaResult.Failed
                }
            }

            try {
                val rows = context.contentResolver.delete(operationUri, null, null)
                if (rows == 1 && isUriDefinitelyAbsent(context, operationUri)) {
                    DeleteMediaResult.Success
                } else {
                    AppLogger.e(
                        "deleteMedia: expected one row and an absent URI, rows=$rows uri=$operationUri"
                    )
                    DeleteMediaResult.Failed
                }
            } catch (error: SecurityException) {
                resolveDeleteAuth(context, operationUri, error)
            }
        } catch (error: Throwable) {
            AppLogger.e("deleteMedia error for $uri", error)
            DeleteMediaResult.Failed
        }
    }

    /** Android 11+：一次授权删除多个公共 MediaStore URI。 */
    @RequiresApi(Build.VERSION_CODES.R)
    fun createBatchDeleteRequest(context: Context, uris: List<Uri>): IntentSender? {
        if (uris.isEmpty()) return null
        return runCatching {
            MediaStore.createDeleteRequest(context.contentResolver, uris).intentSender
        }.getOrElse { error ->
            AppLogger.e("Failed to create batch delete request", error)
            null
        }
    }

    /**
     * 解析删除所需的系统授权：
     * - Android 11+ (R)：MediaStore.createDeleteRequest
     * - Android 10 (Q)：RecoverableSecurityException.userAction.actionIntent.intentSender
     * - 其他：Failed
     */
    private fun resolveDeleteAuth(
        context: Context, contentUri: Uri, error: SecurityException
    ): DeleteMediaResult {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                contentUri.authority == MediaStore.AUTHORITY ->
                DeleteMediaResult.NeedsAuth(
                    MediaStore.createDeleteRequest(
                        context.contentResolver, arrayListOf(contentUri)
                    ).intentSender,
                    retryUri = null,
                    verificationUri = contentUri
                )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && error is RecoverableSecurityException ->
                DeleteMediaResult.NeedsAuth(
                    error.userAction.actionIntent.intentSender,
                    retryUri = contentUri,
                    verificationUri = contentUri
                )
            else -> {
                AppLogger.e("deleteMedia authorization unavailable for $contentUri", error)
                DeleteMediaResult.Failed
            }
        }
    }
}
