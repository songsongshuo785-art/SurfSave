package com.myAllVideoBrowser.util.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.net.toFile
import com.myAllVideoBrowser.util.FileNameCleaner
import com.myAllVideoBrowser.util.FileUtil.Companion.LEGACY_PUBLIC_RELATIVE_PATH
import com.myAllVideoBrowser.util.FileUtil.Companion.PUBLIC_RELATIVE_PATH
import com.myAllVideoBrowser.util.FileUtil.MediaEntry
import com.myAllVideoBrowser.util.FileUtil.MediaStorageClass
import com.myAllVideoBrowser.util.storage.MediaUriAccess.isFileApiSupportedByUri
import com.myAllVideoBrowser.util.storage.MediaUriAccess.queryStringColumn
import com.myAllVideoBrowser.util.storage.StoragePaths.getPrivateDownloadsDir
import com.myAllVideoBrowser.util.storage.StoragePaths.isLegacyPublicFile
import com.myAllVideoBrowser.util.storage.StoragePaths.isManagedPublicFile
import com.myAllVideoBrowser.util.storage.StoragePaths.isSharedPublicFile
import com.myAllVideoBrowser.util.storage.StoragePaths.legacyPublicDownloadsDir
import com.myAllVideoBrowser.util.storage.StoragePaths.publicDownloadsDir
import java.io.File
import java.util.Locale

/** Exact-name lookup and listing. Media identity comes from the URI, never the display name. */
internal object MediaCatalog {
    private val PUBLIC_MEDIA_EXTENSIONS = setOf(
        "mp4",
        "mp3",
        "m4a",
        "webm",
        "mkv",
        "aac",
        "wav",
        "ogg",
        "opus",
        "flac",
        "mov",
        "3gp",
        "jpg",
        "jpeg",
        "png",
        "gif",
        "webp",
        "avif",
        "heic",
        "heif",
        "bmp",
        "svg"
    )

    fun listFiles(context: Context): List<MediaEntry> {
        val result = mutableListOf<MediaEntry>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            result.addAll(getPublicDownloadsDirFilesObjMediaStore(context))
        } else {
            result.addAll(listLegacyPublicFiles())
        }
        result.addAll(
            getPrivateDownloadsDirFilesObj(
                context,
                isExternal = true,
                storageClass = MediaStorageClass.EXTERNAL_PRIVATE
            )
        )
        result.addAll(
            getPrivateDownloadsDirFilesObj(
                context,
                isExternal = false,
                storageClass = MediaStorageClass.INTERNAL_PRIVATE
            )
        )

        return result.distinctBy { it.uri.toString() }

    }

    /** Exact, non-recursive duplicate lookup used by the queue and final publishers. */
    fun hasDownloadWithName(context: Context, displayName: String): Boolean {
        if (displayName.isBlank()) return false
        val publicExists = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            hasVisiblePublicMediaStoreName(context.contentResolver, displayName)
        } else {
            File(publicDownloadsDir, displayName).isFile ||
                File(legacyPublicDownloadsDir, displayName).isFile
        }
        if (publicExists) return true
        return File(getPrivateDownloadsDir(context, true), displayName).isFile ||
            File(getPrivateDownloadsDir(context, false), displayName).isFile
    }

    fun isFileWithNameNotExists(context: Context, uri: Uri, newName: String): Boolean {
        if (newName.isBlank()) return false
        if (isFileApiSupportedByUri(context, uri)) {
            return !File(uri.toFile().parentFile, newName).exists()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        val contentUri = findMediaStoreContentUri(context, uri)
        val relativePath = contentUri?.let {
            queryStringColumn(
                context.contentResolver,
                it,
                MediaStore.MediaColumns.RELATIVE_PATH
            )
        } ?: return true
        return !hasMediaStoreNameAtPath(
            context.contentResolver,
            newName,
            relativePath,
            contentUri
        )
    }

    fun uniqueMediaTarget(context: Context, requestedTarget: File): File {
        val parent = requestedTarget.parentFile ?: publicDownloadsDir
        val normalizedName = sanitizeDisplayName(requestedTarget.name)
        var candidate = File(parent, normalizedName)
        if (!mediaTargetExists(context, candidate)) return candidate

        val extension = candidate.extension.takeIf { it.isNotBlank() }?.let { ".$it" }.orEmpty()
        val base = candidate.nameWithoutExtension.ifBlank { "download" }
        var counter = 1
        do {
            candidate = File(parent, "${base}_cp$counter$extension")
            counter += 1
        } while (mediaTargetExists(context, candidate))
        return candidate
    }

    fun resolveMediaUri(context: Context, target: File): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isManagedPublicFile(target)) {
            findManagedPublicMediaUri(context, target.name)
        } else {
            target.takeIf { it.isFile }?.let(Uri::fromFile)
        }
    }

    fun isManagedPublicMedia(context: Context, uri: Uri): Boolean {
        if (uri.scheme == "file") {
            return uri.path?.let(::File)?.let(::isManagedPublicFile) == true
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || uri.authority != MediaStore.AUTHORITY) {
            return false
        }
        return queryStringColumn(
            context.contentResolver,
            uri,
            MediaStore.MediaColumns.RELATIVE_PATH
        ) == PUBLIC_RELATIVE_PATH
    }

    fun isSharedPublicMedia(context: Context, uri: Uri): Boolean {
        if (uri.scheme == "file") {
            return uri.path?.let(::File)?.let(::isSharedPublicFile) == true
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || uri.authority != MediaStore.AUTHORITY) {
            return false
        }
        return queryStringColumn(
            context.contentResolver,
            uri,
            MediaStore.MediaColumns.RELATIVE_PATH
        ) in visiblePublicRelativePaths()
    }

    private fun mediaTargetExists(context: Context, target: File): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isManagedPublicFile(target)) {
            hasManagedMediaStoreName(context.contentResolver, target.name)
        } else {
            target.exists()
        }
    }

    fun sanitizeDisplayName(
        requestedName: String,
        forcedExtension: String? = null
    ): String {
        val leafName = File(requestedName).name
        val requestedExtension = leafName.substringAfterLast('.', "")
        val baseName = if (requestedExtension.isBlank()) {
            leafName
        } else {
            leafName.substringBeforeLast('.')
        }
        val cleanBase = FileNameCleaner.cleanFileName(baseName)
        val extension = (forcedExtension ?: requestedExtension)
            .filter { it.isLetterOrDigit() }
        return if (extension.isBlank()) cleanBase else "$cleanBase.$extension"
    }

    /**
     * 把 file:// uri 映射成 MediaStore 的 content Uri（依次查 Downloads 与 Video：下载视频常落在 Downloads）；
     * content://（非 document，document 已在 deleteMedia 开头处理）直接返回。
     */
    fun findMediaStoreContentUri(context: Context, uri: Uri): Uri? {
        if (uri.scheme == "content") return uri
        if (uri.scheme != "file") return null
        val file = uri.path?.let(::File) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relativePath = when {
                isManagedPublicFile(file) -> PUBLIC_RELATIVE_PATH
                isLegacyPublicFile(file) -> LEGACY_PUBLIC_RELATIVE_PATH
                else -> return null
            }
            return findPublicMediaUri(context, file.name, relativePath)
        }

        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Video.Media._ID),
            "${MediaStore.Video.Media.DATA} = ?",
            arrayOf(file.absolutePath),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return ContentUris.withAppendedId(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    cursor.getLong(0)
                )
            }
        }
        return null
    }

    private fun getPrivateDownloadsDirFilesObj(
        context: Context,
        isExternal: Boolean,
        storageClass: MediaStorageClass
    ): List<MediaEntry> {
        val directory = getPrivateDownloadsDir(context, isExternal)
        if (!directory.exists()) {
            directory.mkdirs()
        }
        return directory.listFiles().orEmpty()
            .filter(File::isFile)
            .map { mediaEntryForFile(it, storageClass) }
    }

    internal fun listLegacyPublicFiles(): List<MediaEntry> {
        return publicMediaFilesIn(publicDownloadsDir, MediaStorageClass.MANAGED_PUBLIC) +
            publicMediaFilesIn(legacyPublicDownloadsDir, MediaStorageClass.LEGACY_PUBLIC)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun getPublicDownloadsDirFilesObjMediaStore(
        context: Context
    ): List<MediaEntry> {
        val files = mutableListOf<MediaEntry>()
        val targetUri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        context.contentResolver.query(
            targetUri,
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH
            ),
            "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?) AND " +
                "${MediaStore.MediaColumns.IS_PENDING} = 0",
            visiblePublicRelativePaths().toTypedArray(),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                val name = cursor.getString(nameColumn)
                if (name.substringAfterLast('.', "").lowercase(Locale.US) in PUBLIC_MEDIA_EXTENSIONS) {
                    val contentUri = ContentUris.withAppendedId(targetUri, id)
                    val storageClass = when (cursor.getString(pathColumn)) {
                        PUBLIC_RELATIVE_PATH -> MediaStorageClass.MANAGED_PUBLIC
                        LEGACY_PUBLIC_RELATIVE_PATH -> MediaStorageClass.LEGACY_PUBLIC
                        else -> continue
                    }
                    files += MediaEntry(
                        id = stableMediaId(contentUri),
                        displayName = name,
                        uri = contentUri,
                        storageClass = storageClass
                    )
                }
            }
        }
        return files
    }

    private fun publicMediaFilesIn(
        directory: File,
        storageClass: MediaStorageClass
    ): List<MediaEntry> {
        return directory.listFiles().orEmpty()
            .filter { file ->
                file.isFile && file.extension.lowercase(Locale.US) in PUBLIC_MEDIA_EXTENSIONS
            }
            .map { mediaEntryForFile(it, storageClass) }
    }

    private fun mediaEntryForFile(file: File, storageClass: MediaStorageClass): MediaEntry {
        val uri = Uri.fromFile(file)
        return MediaEntry(
            id = stableMediaId(uri),
            displayName = file.name,
            uri = uri,
            storageClass = storageClass
        )
    }

    private fun stableMediaId(uri: Uri): Long {
        var hash = -0x340d631b7bdddcdbL
        uri.toString().forEach { character ->
            hash = hash xor character.code.toLong()
            hash *= 0x100000001b3L
        }
        return hash
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun hasManagedMediaStoreName(
        contentResolver: ContentResolver,
        displayName: String,
        excludeUri: Uri? = null
    ): Boolean {
        return hasMediaStoreNameAtPath(
            contentResolver,
            displayName,
            PUBLIC_RELATIVE_PATH,
            excludeUri
        )
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun hasMediaStoreNameAtPath(
        contentResolver: ContentResolver,
        displayName: String,
        relativePath: String,
        excludeUri: Uri? = null
    ): Boolean {
        val excludedId = excludeUri?.let { runCatching { ContentUris.parseId(it) }.getOrNull() }
        val baseSelection =
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND " +
                "${MediaStore.MediaColumns.IS_PENDING} = 0"
        val selection = if (excludedId == null) {
            baseSelection
        } else {
            "$baseSelection AND ${MediaStore.MediaColumns._ID} != ?"
        }
        val args = if (excludedId == null) {
            arrayOf(displayName, relativePath)
        } else {
            arrayOf(displayName, relativePath, excludedId.toString())
        }
        return contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            selection,
            args,
            null
        )?.use { it.moveToFirst() } == true
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun hasVisiblePublicMediaStoreName(
        contentResolver: ContentResolver,
        displayName: String
    ): Boolean {
        return contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?) AND " +
                "${MediaStore.MediaColumns.IS_PENDING} = 0",
            arrayOf(displayName, PUBLIC_RELATIVE_PATH, LEGACY_PUBLIC_RELATIVE_PATH),
            null
        )?.use { it.moveToFirst() } == true
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun findManagedPublicMediaUri(context: Context, displayName: String): Uri? {
        return findPublicMediaUri(context, displayName, PUBLIC_RELATIVE_PATH)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun findPublicMediaUri(
        context: Context,
        displayName: String,
        relativePath: String
    ): Uri? {
        return context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND " +
                "${MediaStore.MediaColumns.IS_PENDING} = 0",
            arrayOf(displayName, relativePath),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            ContentUris.withAppendedId(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
            )
        }
    }

    fun visiblePublicRelativePaths(): List<String> {
        return listOf(PUBLIC_RELATIVE_PATH, LEGACY_PUBLIC_RELATIVE_PATH)
    }
}
