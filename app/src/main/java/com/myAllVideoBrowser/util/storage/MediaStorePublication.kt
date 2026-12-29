package com.myAllVideoBrowser.util.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.ContentLengthProbe
import com.myAllVideoBrowser.util.ContentLengthResolver
import com.myAllVideoBrowser.util.DownloadedMediaValidator
import com.myAllVideoBrowser.util.FileUtil.Companion.PUBLIC_RELATIVE_PATH
import com.myAllVideoBrowser.util.FileUtil.PublishResult
import com.myAllVideoBrowser.util.FileUtil.UriExistence
import com.myAllVideoBrowser.util.storage.MediaCatalog.hasManagedMediaStoreName
import com.myAllVideoBrowser.util.storage.MediaFileOperations.failPublish
import com.myAllVideoBrowser.util.storage.MediaUriAccess.getContentLength
import com.myAllVideoBrowser.util.storage.MediaUriAccess.isUriDefinitelyAbsent
import com.myAllVideoBrowser.util.storage.MediaUriAccess.openSourceInputStream
import com.myAllVideoBrowser.util.storage.MediaUriAccess.uriExistence
import java.io.IOException
import java.util.Locale

/** Pending-row transaction, content validation, publication and cleanup on Android 10+. */
internal object MediaStorePublication {
    /** Extensions that a binary image signature can authoritatively override. */
    private val IMAGE_SIGNATURE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "heic", "heif"
    )
    private const val IMAGE_SIGNATURE_PROBE_BYTES = 64

    @RequiresApi(Build.VERSION_CODES.Q)
    fun publishMediaStoreCopy(
        context: Context,
        sourceUri: Uri,
        displayName: String
    ): PublishResult {
        val sourceLength = getContentLength(context, sourceUri)
        if (sourceLength == 0L) {
            return failPublish(
                "MediaStore 发布：源长度为 0",
                "sourceUri=${sourceUri} fileName=${displayName} 设备API=${Build.VERSION.SDK_INT}"
            )
        }
        if (hasManagedMediaStoreName(context.contentResolver, displayName)) {
            return failPublish(
                "MediaStore 发布：目标重名",
                "displayName=${displayName} relativePath=${PUBLIC_RELATIVE_PATH}"
            )
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(
                MediaStore.MediaColumns.MIME_TYPE,
                mimeTypeForPublishedMedia(context, sourceUri, displayName)
            )
            put(MediaStore.MediaColumns.RELATIVE_PATH, PUBLIC_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val insertedUri = context.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values
        ) ?: return failPublish(
            "MediaStore 发布：insert 返回 null",
            "displayName=${displayName} relativePath=${PUBLIC_RELATIVE_PATH} " +
                "sourceUri=${sourceUri} sourceLength=${sourceLength} 设备API=${Build.VERSION.SDK_INT}"
        )

        var copiedBytes: Long? = null
        var targetLengthProbe: ContentLengthProbe? = null
        return try {
            val copied = openSourceInputStream(context, sourceUri).use { input ->
                val output = context.contentResolver.openOutputStream(insertedUri, "w")
                    ?: throw IOException("MediaStore returned no output stream")
                output.use {
                    val count = input.copyTo(it)
                    it.flush()
                    count
                }
            }
            copiedBytes = copied
            if (copied <= 0L || (sourceLength >= 0L && copied != sourceLength)) {
                throw IOException("Copied byte count does not match the source")
            }

            val pending = queryMediaStoreRecord(context.contentResolver, insertedUri)
                ?: throw IOException("Pending MediaStore record disappeared")
            if (pending.displayName != displayName ||
                pending.relativePath != PUBLIC_RELATIVE_PATH ||
                pending.isPending != 1
            ) {
                throw IOException(
                    "Pending MediaStore record failed verification " +
                        "(expect name=${displayName} path=${PUBLIC_RELATIVE_PATH} pending=1; " +
                        "actual name=${pending.displayName} path=${pending.relativePath} " +
                        "pending=${pending.isPending} size=${pending.size})"
                )
            }

            val publishedRows = context.contentResolver.update(
                insertedUri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null
            )
            if (publishedRows != 1) {
                throw IOException("Expected one published MediaStore row, got ${publishedRows}")
            }
            val published = queryMediaStoreRecord(context.contentResolver, insertedUri)
                ?: throw IOException("Published MediaStore record disappeared")
            if (published.displayName != displayName ||
                published.relativePath != PUBLIC_RELATIVE_PATH ||
                published.isPending != 0
            ) {
                throw IOException(
                    "Published MediaStore record failed verification " +
                        "(expect name=${displayName} path=${PUBLIC_RELATIVE_PATH} pending=0; " +
                        "actual name=${published.displayName} path=${published.relativePath} " +
                        "pending=${published.isPending} size=${published.size}; publishedRows=${publishedRows})"
                )
            }

            targetLengthProbe = ContentLengthResolver.resolve(context, insertedUri)
            if (targetLengthProbe?.length != copied) {
                throw IOException(
                    "Published media length failed verification " +
                        "(expected=${copied} actual=${targetLengthProbe?.length} " +
                        "mediaStoreReportedSize=${targetLengthProbe?.mediaStoreReportedSize} " +
                        "descriptorSize=${targetLengthProbe?.descriptorSize} " +
                        "assetDescriptorSize=${targetLengthProbe?.assetDescriptorSize} " +
                        "countedSize=${targetLengthProbe?.countedSize})"
                )
            }
            DownloadedMediaValidator.validate(context, insertedUri)?.let { validationError ->
                throw IOException("Published media validation failed: ${validationError}")
            }
            if (uriExistence(context, insertedUri) != UriExistence.Exists) {
                throw IOException("Published media URI is not definitely present")
            }

            PublishResult.Success(insertedUri, displayName)
        } catch (error: Throwable) {
            AppLogger.e("MediaStore publication failed for ${displayName}", error)
            val cleanupFailure = cleanupInsertedMediaStoreRow(context, insertedUri)
            failPublish(
                "MediaStore 发布失败：${error.message}",
                "displayName=${displayName} relativePath=${PUBLIC_RELATIVE_PATH} " +
                    "insertedUri=${insertedUri} sourceUri=${sourceUri} sourceLength=${sourceLength} " +
                    "copiedBytes=${copiedBytes} " +
                    "mediaStoreReportedSize=${targetLengthProbe?.mediaStoreReportedSize ?: runCatching { queryMediaStoreRecord(context.contentResolver, insertedUri)?.size }.getOrNull()} " +
                    "descriptorSize=${targetLengthProbe?.descriptorSize} " +
                    "assetDescriptorSize=${targetLengthProbe?.assetDescriptorSize} " +
                    "countedSize=${targetLengthProbe?.countedSize} " +
                    "设备API=${Build.VERSION.SDK_INT}" +
                    if (cleanupFailure != null) "\n[清理] $cleanupFailure" else "",
                error
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun cleanupInsertedMediaStoreRow(context: Context, uri: Uri): String? {
        val rows = runCatching { context.contentResolver.delete(uri, null, null) }
            .getOrElse { error ->
                AppLogger.e("Failed to clean MediaStore row $uri", error)
                -1
            }
        val absent = isUriDefinitelyAbsent(context, uri)
        return if (rows == 1 && absent) {
            null
        } else {
            val reason = "MediaStore row cleanup was incomplete: rows=$rows absent=$absent uri=$uri"
            AppLogger.e(reason)
            reason
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun queryMediaStoreRecord(
        contentResolver: ContentResolver,
        uri: Uri
    ): MediaStoreRecord? {
        return contentResolver.query(
            uri,
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.SIZE
            ),
            null,
            null,
            null
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            MediaStoreRecord(
                displayName = cursor.getString(
                    cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                ),
                relativePath = cursor.getString(
                    cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                ),
                isPending = cursor.getInt(
                    cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)
                ),
                size = cursor.getLong(
                    cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                )
            )
        }
    }

    private fun mimeTypeForName(displayName: String): String {
        return MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(displayName.substringAfterLast('.', ""))
            ?: "application/octet-stream"
    }

    /**
     * The WebView cannot always see the real Content-Type for an image, so the
     * candidate name may carry the wrong image extension. When the binary
     * signature disagrees with the extension, publish the signature-derived
     * MIME type so MediaStore never records e.g. image/jpeg for WebP bytes.
     *
     * The display name is intentionally kept as-is: callers resolve the
     * published row by `target.name`, so renaming here would make the file
     * unfindable after the move.
     */
    private fun mimeTypeForPublishedMedia(
        context: Context,
        sourceUri: Uri,
        displayName: String
    ): String {
        val declared = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (declared !in IMAGE_SIGNATURE_EXTENSIONS) return mimeTypeForName(displayName)

        val detected = detectSourceImageExtension(context, sourceUri)
            ?: return mimeTypeForName(displayName)
        if (canonicalImageExtension(declared) == canonicalImageExtension(detected)) {
            return mimeTypeForName(displayName)
        }

        return DownloadedMediaValidator.imageMimeTypeForExtension(detected)
            ?: mimeTypeForName(displayName)
    }

    private fun detectSourceImageExtension(context: Context, sourceUri: Uri): String? {
        return runCatching {
            openSourceInputStream(context, sourceUri).use { input ->
                val buffer = ByteArray(IMAGE_SIGNATURE_PROBE_BYTES)
                var total = 0
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read <= 0) break
                    total += read
                }
                DownloadedMediaValidator.detectImageExtension(buffer.copyOf(total))
            }
        }.getOrNull()
    }

    private fun canonicalImageExtension(extension: String): String = when (extension) {
        "jpeg" -> "jpg"
        "heif" -> "heic"
        else -> extension
    }

    private data class MediaStoreRecord(
        val displayName: String,
        val relativePath: String,
        val isPending: Int,
        val size: Long
    )
}
