package com.myAllVideoBrowser.util.storage

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.net.toFile
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FileUtil.CopyResult
import com.myAllVideoBrowser.util.FileUtil.MoveResult
import com.myAllVideoBrowser.util.FileUtil.PublishResult
import com.myAllVideoBrowser.util.FileUtil.UriExistence
import com.myAllVideoBrowser.util.storage.MediaCatalog.sanitizeDisplayName
import com.myAllVideoBrowser.util.storage.MediaCatalog.uniqueMediaTarget
import com.myAllVideoBrowser.util.storage.MediaFileOperations.failMove
import com.myAllVideoBrowser.util.storage.MediaFileOperations.failPublish
import com.myAllVideoBrowser.util.storage.MediaFileOperations.renameWithLock
import com.myAllVideoBrowser.util.storage.MediaFileOperations.scanFile
import com.myAllVideoBrowser.util.storage.MediaStorePublication.publishMediaStoreCopy
import com.myAllVideoBrowser.util.storage.MediaUriAccess.deleteSourceAndVerify
import com.myAllVideoBrowser.util.storage.MediaUriAccess.getContentLength
import com.myAllVideoBrowser.util.storage.MediaUriAccess.isFileApiSupportedByUri
import com.myAllVideoBrowser.util.storage.MediaUriAccess.openSourceInputStream
import com.myAllVideoBrowser.util.storage.MediaUriAccess.uriExistence
import com.myAllVideoBrowser.util.storage.StoragePaths.isManagedPublicFile
import com.myAllVideoBrowser.util.storage.StoragePaths.publicDownloadsDir
import java.io.File
import java.nio.file.Files

/** Source-preserving copy plus verified moves to private or shared destinations. */
internal object MediaTransfers {
    /**
     * Copy/publish media into SurfSave's public Downloads location and fully verify the
     * destination. The source is deliberately kept intact; callers may bind persistent
     * metadata first and only then call [deletePublishedSource].
     */
    fun publishMediaCopy(context: Context, sourceUri: Uri, fileName: String): PublishResult {
        if (uriExistence(context, sourceUri) != UriExistence.Exists) {
            return failPublish(
                "媒体发布：源不存在",
                "sourceUri=${sourceUri} fileName=${fileName} 设备API=${Build.VERSION.SDK_INT}"
            )
        }
        val displayName = sanitizeDisplayName(fileName)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishMediaStoreCopy(context, sourceUri, displayName)
        } else {
            publishLegacyPublicCopy(context, sourceUri, displayName)
        }
    }

    /** Delete a newly published destination when persistent metadata binding failed. */
    fun cleanupPublishedMedia(context: Context, uri: Uri): Boolean {
        return deleteSourceAndVerify(context, uri) == UriExistence.NotFound
    }

    /** Delete the old source only after persistent metadata points at the published target. */
    fun deletePublishedSource(context: Context, sourceUri: Uri): Boolean {
        return deleteSourceAndVerify(context, sourceUri) == UriExistence.NotFound
    }

    /**
     * Copy a media item into an app-private SurfSave directory without deleting the source.
     * The caller must update persistent metadata first and only then remove the old file.
     */
    fun copyMediaToPrivateDir(
        context: Context,
        sourceUri: Uri,
        targetDir: File,
        fileName: String,
    ): CopyResult {
        if (uriExistence(context, sourceUri) != UriExistence.Exists) {
            return CopyResult(false, reason = "Source does not exist")
        }
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return CopyResult(false, reason = "Unable to create target directory")
        }
        val sourceLength = getContentLength(context, sourceUri)
        val target = uniqueMediaTarget(context, File(targetDir, fileName))
        val temporary = File(targetDir, "${target.name}.tmp")
        return try {
            val copied = openSourceInputStream(context, sourceUri).use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
            if (copied <= 0L ||
                (sourceLength > 0L && copied != sourceLength) ||
                temporary.length() != copied
            ) {
                temporary.delete()
                return CopyResult(false, reason = "Copied byte count does not match the source")
            }
            if (!temporary.renameTo(target)) {
                temporary.delete()
                return CopyResult(false, reason = "Unable to publish the copied file")
            }
            CopyResult(true, Uri.fromFile(target))
        } catch (error: Throwable) {
            temporary.delete()
            AppLogger.e("Failed to copy media into $targetDir", error)
            CopyResult(false, reason = error.message ?: "Copy failed")
        }
    }

    @SuppressLint("NewApi")
    fun moveMediaWithReason(context: Context, from: Uri, to: Uri): MoveResult {
        if (to.scheme == "file") {
            val target = to.path?.let(::File) ?: return failMove(
                "moveMedia：目标无路径",
                "to=$to 设备API=${Build.VERSION.SDK_INT}"
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isManagedPublicFile(target)) {
                // moveFileToDownloadsFolder 返回 MoveResult（含完整 detail）；此处不再重复写日志
                return moveFileToDownloadsFolder(context, from, target.name)
            }
            if (isFileApiSupportedByUri(context, to)) {
                val moveResult = moveToFileWithReason(context, from, target)
                if (moveResult.ok) {
                    return moveResult
                }
                val reason = moveResult.reason ?: "文件移动失败"
                val detail = moveResult.detail ?: failMove(
                    "moveMedia：文件移动失败",
                    "from=$from to=$target 设备API=${Build.VERSION.SDK_INT} " +
                        "fromExists=${uriExistence(context, from)} toExists=${uriExistence(context, to)} " +
                        "reason=$reason"
                ).detail.orEmpty()
                return MoveResult(false, reason, detail)
            }
        }
        AppLogger.e("Unsupported media move destination: $to")
        return failMove(
            "moveMedia：不支持的移动目标",
            "from=$from to=$to 设备API=${Build.VERSION.SDK_INT}"
        )
    }

    private fun moveToFile(context: Context, sourceUri: Uri, target: File): Boolean {
        return moveToFileWithReason(context, sourceUri, target).ok
    }

    /** 文件移动（非 MediaStore 路径），返回 null=成功，非 null=失败原因。 */
    private fun moveToFileWithReason(context: Context, sourceUri: Uri, target: File): MoveResult {
        if (uriExistence(context, sourceUri) != UriExistence.Exists) {
            return failMove("moveToFile：源不存在", "sourceUri=$sourceUri target=$target")
        }
        if (target.exists()) {
            return failMove("moveToFile：目标已存在", "target=$target")
        }
        val parent = target.parentFile ?: return failMove("moveToFile：目标无父目录", "target=$target")
        if (!parent.exists() && !parent.mkdirs()) {
            return failMove("moveToFile：无法创建目标目录", "parent=$parent")
        }
        val sourceLength = getContentLength(context, sourceUri)

        if (sourceUri.scheme == "file") {
            val source = sourceUri.toFile()
            val moved = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Files.move(source.toPath(), target.toPath())
                    true
                } else {
                    renameWithLock(source, target)
                }
            } catch (error: Throwable) {
                AppLogger.e("File move failed from $source to $target", error)
                false
            }
            if (!moved || source.exists() || !target.isFile) {
                return failMove(
                    "moveToFile：移动后状态异常",
                    "moved=$moved sourceExists=${source.exists()} targetIsFile=${target.isFile} " +
                        "source=$source target=$target 设备API=${Build.VERSION.SDK_INT}"
                )
            }
            if (sourceLength >= 0L && target.length() != sourceLength) {
                return failMove(
                    "moveToFile：移动后长度不匹配",
                    "expected=$sourceLength actual=${target.length()} target=$target"
                )
            }
        } else {
            val copied = try {
                openSourceInputStream(context, sourceUri).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (error: Throwable) {
                AppLogger.e("Content copy failed from $sourceUri to $target", error)
                target.delete()
                return failMove("moveToFile：复制失败", "sourceUri=$sourceUri target=$target", error)
            }
            if (copied <= 0L || (sourceLength >= 0L && copied != sourceLength) || target.length() != copied) {
                target.delete()
                return failMove(
                    "moveToFile：复制字节数不匹配",
                    "expected=$sourceLength copied=$copied targetSize=${target.length()} target=$target"
                )
            }
            when (val deletion = deleteSourceAndVerify(context, sourceUri)) {
                UriExistence.NotFound -> Unit
                UriExistence.Exists -> {
                    target.delete()
                    return failMove("moveToFile：复制后源仍存在", "sourceUri=$sourceUri target=$target")
                }
                is UriExistence.Unknown -> return failMove(
                    "moveToFile：无法验证源删除",
                    "sourceUri=$sourceUri reason=${deletion.reason}"
                )
            }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && isManagedPublicFile(target)) {
            scanFile(context, target)
        }
        return if (target.isFile && (sourceLength < 0L || target.length() == sourceLength)) {
            MoveResult(true)
        } else {
            failMove(
                "moveToFile：最终状态异常",
                "targetIsFile=${target.isFile} targetSize=${target.length()} expected=$sourceLength target=$target"
            )
        }
    }


    @RequiresApi(Build.VERSION_CODES.Q)
    private fun moveFileToDownloadsFolder(
        context: Context,
        sourceUri: Uri,
        fileName: String
    ): MoveResult {
        return when (val published = publishMediaCopy(context, sourceUri, fileName)) {
            is PublishResult.Failed -> MoveResult(false, published.reason, published.detail)
            is PublishResult.Success -> {
                when (val sourceState = deleteSourceAndVerify(context, sourceUri)) {
                    UriExistence.NotFound -> MoveResult(true)
                    UriExistence.Exists -> {
                        val rolledBack = cleanupPublishedMedia(context, published.uri)
                        failMove(
                            "MediaStore 发布：源删除失败",
                            "sourceUri=${sourceUri} targetUri=${published.uri} " +
                                "targetRollback=${rolledBack} 设备API=${Build.VERSION.SDK_INT}"
                        )
                    }
                    is UriExistence.Unknown -> {
                        failMove(
                            "MediaStore 发布：无法验证源删除",
                            "sourceUri=${sourceUri} targetUri=${published.uri} " +
                                "reason=${sourceState.reason} 设备API=${Build.VERSION.SDK_INT}"
                        )
                    }
                }
            }
        }
    }

    private fun publishLegacyPublicCopy(
        context: Context,
        sourceUri: Uri,
        displayName: String
    ): PublishResult {
        val target = File(publicDownloadsDir, displayName)
        if (target.exists()) {
            return failPublish(
                "媒体发布：目标重名",
                "target=${target} sourceUri=${sourceUri} 设备API=${Build.VERSION.SDK_INT}"
            )
        }
        val parent = target.parentFile
            ?: return failPublish("媒体发布：目标无父目录", "target=${target}")
        if (!parent.exists() && !parent.mkdirs()) {
            return failPublish("媒体发布：无法创建公共目录", "parent=${parent}")
        }

        val sourceLength = getContentLength(context, sourceUri)
        return try {
            val copied = openSourceInputStream(context, sourceUri).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            if (copied <= 0L ||
                (sourceLength >= 0L && copied != sourceLength) ||
                target.length() != copied
            ) {
                target.delete()
                return failPublish(
                    "媒体发布：复制字节数不匹配",
                    "expected=${sourceLength} copied=${copied} targetSize=${target.length()} target=${target}"
                )
            }
            scanFile(context, target)
            PublishResult.Success(Uri.fromFile(target), target.name)
        } catch (error: Throwable) {
            target.delete()
            failPublish(
                "媒体发布失败：${error.message}",
                "sourceUri=${sourceUri} target=${target} sourceLength=${sourceLength}",
                error
            )
        }
    }
}
