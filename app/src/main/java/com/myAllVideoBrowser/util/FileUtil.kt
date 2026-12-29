package com.myAllVideoBrowser.util

import android.annotation.SuppressLint
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.myAllVideoBrowser.util.storage.DocumentMediaOperations
import com.myAllVideoBrowser.util.storage.DownloadDirectories
import com.myAllVideoBrowser.util.storage.DownloadStorage
import com.myAllVideoBrowser.util.storage.DownloadStorageState
import com.myAllVideoBrowser.util.storage.MediaCatalog
import com.myAllVideoBrowser.util.storage.MediaTransfers
import com.myAllVideoBrowser.util.storage.MediaUriAccess
import com.myAllVideoBrowser.util.storage.PrivateDirectoryMigration
import com.myAllVideoBrowser.util.storage.StoragePaths
import java.io.File
import java.text.DecimalFormat
import java.util.Arrays
import javax.inject.Inject

/** Compatibility API for existing callers and persisted media result types. */
class FileUtil internal constructor(internal val downloadStorage: DownloadStorage) {
    @Inject constructor() : this(processStorage)

    companion object {
        private val processStorage = DownloadStorageState()

        // Source compatibility for the old flags. All production writers publish a complete selection.
        var INITIIALIZED: Boolean
            get() = processStorage.snapshot.initialized
            set(value) = processStorage.updateLegacy { it.copy(initialized = value) }

        var IS_EXTERNAL_STORAGE_USE: Boolean
            get() = processStorage.snapshot.mode.external
            set(value) = processStorage.updateLegacy { it.copy(mode = it.mode.copy(external = value)) }

        var IS_APP_DATA_DIR_USE: Boolean
            get() = processStorage.snapshot.mode.appDirectory
            set(value) = processStorage.updateLegacy { it.copy(mode = it.mode.copy(appDirectory = value)) }

        const val FOLDER_NAME = "SurfSave"

        const val TMP_DATA_FOLDER_NAME = "surfsave_tmp_data"
        const val LEGACY_FOLDER_NAME = "SuperX"
        const val LEGACY_TMP_DATA_FOLDER_NAME = "superx_tmp_data"
        val PUBLIC_RELATIVE_PATH = "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER_NAME/"
        val LEGACY_PUBLIC_RELATIVE_PATH = "${Environment.DIRECTORY_DOWNLOADS}/"

        private const val KB = 1024
        private const val MB = 1024 * 1024
        private const val GB = 1024 * 1024 * 1024

        fun getFileSizeReadable(length: Double): String {

            val decimalFormat = DecimalFormat("#.##")
            return when {
                length > GB -> decimalFormat.format(length / GB) + " GB"
                length > MB -> decimalFormat.format(length / MB) + " MB"
                length > KB -> decimalFormat.format(length / KB) + " KB"
                else -> decimalFormat.format(length) + " B"
            }
        }

        fun getFreeDiskSpace(path: File): Long {
            if (!path.exists()) {
                throw IllegalArgumentException("Path does not exist")
            }

            val stats = StatFs(path.absolutePath)
            return stats.availableBlocksLong * stats.blockSizeLong
        }

        fun calculateFolderSize(directory: File): Long {
            var length = 0L
            if (directory.isDirectory) {
                for (file in directory.listFiles() ?: emptyArray()) {
                    length += calculateFolderSize(file)
                }
            } else {
                length += directory.length()
            }
            return length
        }

        fun isExternalStorageWritable(): Boolean {
            return Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED
        }
    }

    enum class MediaStorageClass {
        MANAGED_PUBLIC,
        LEGACY_PUBLIC,
        EXTERNAL_PRIVATE,
        INTERNAL_PRIVATE
    }

    data class MediaEntry(
        val id: Long,
        val displayName: String,
        val uri: Uri,
        val storageClass: MediaStorageClass
    )

    private val directories = DownloadDirectories(downloadStorage)

    val folderDir: File
        get() = directories.folderDir

    val publicDownloadsDir: File
        get() = StoragePaths.publicDownloadsDir

    val legacyPublicDownloadsDir: File
        get() = StoragePaths.legacyPublicDownloadsDir

    val tmpDir: File
        get() = directories.tmpDir

    fun migrateLegacyPrivateStorage(context: Context): Unit =
        PrivateDirectoryMigration.migrateLegacyPrivateStorage(context)

    val listFiles: List<MediaEntry>
        get() = MediaCatalog.listFiles(ContextUtils.getApplicationContext())

    fun isFreeSpaceAvailable(): Boolean = directories.isFreeSpaceAvailable()

    fun ensureDownloadDestination(): Boolean = directories.ensureDownloadDestination()

    fun ensurePublicDownloadDestination(): Boolean = directories.ensurePublicDownloadDestination()

    /** Exact, non-recursive duplicate lookup used by the queue and final publishers. */
    fun hasDownloadWithName(context: Context, displayName: String): Boolean =
        MediaCatalog.hasDownloadWithName(context, displayName)

    fun isFileWithNameNotExists(context: Context, uri: Uri, newName: String): Boolean =
        MediaCatalog.isFileWithNameNotExists(context, uri, newName)

    fun uniqueMediaTarget(context: Context, requestedTarget: File): File =
        MediaCatalog.uniqueMediaTarget(context, requestedTarget)

    fun resolveMediaUri(context: Context, target: File): Uri? = MediaCatalog.resolveMediaUri(context, target)

    fun isManagedPublicMedia(context: Context, uri: Uri): Boolean =
        MediaCatalog.isManagedPublicMedia(context, uri)

    fun isSharedPublicMedia(context: Context, uri: Uri): Boolean =
        MediaCatalog.isSharedPublicMedia(context, uri)

    @Synchronized
    @SuppressLint("NewApi")
    fun moveMedia(context: Context, from: Uri, to: Uri): Boolean {
        return moveMediaWithReason(context, from, to).ok
    }

    /** 移动结果：ok 是否成功；reason 为失败时的简洁原因；detail 为完整结构化诊断报告（供任务日志/全局日志）。 */
    data class MoveResult(
        val ok: Boolean,
        val reason: String? = null,
        val detail: String? = null
    )

    sealed class PublishResult {
        data class Success(val uri: Uri, val fileName: String) : PublishResult()
        data class Failed(val reason: String, val detail: String) : PublishResult()
    }

    /**
     * Copy/publish media into SurfSave's public Downloads location and fully verify the
     * destination. The source is deliberately kept intact; callers may bind persistent
     * metadata first and only then call [deletePublishedSource].
     */
    @Synchronized
    fun publishMediaCopy(context: Context, sourceUri: Uri, fileName: String): PublishResult =
        MediaTransfers.publishMediaCopy(context, sourceUri, fileName)

    /** Delete a newly published destination when persistent metadata binding failed. */
    fun cleanupPublishedMedia(context: Context, uri: Uri): Boolean =
        MediaTransfers.cleanupPublishedMedia(context, uri)

    /** Delete the old source only after persistent metadata points at the published target. */
    fun deletePublishedSource(context: Context, sourceUri: Uri): Boolean =
        MediaTransfers.deletePublishedSource(context, sourceUri)

    data class CopyResult(
        val ok: Boolean,
        val uri: Uri? = null,
        val reason: String? = null,
    )

    /**
     * Copy a media item into an app-private SurfSave directory without deleting the source.
     * The caller must update persistent metadata first and only then remove the old file.
     */
    @Synchronized
    fun copyMediaToPrivateDir(
        context: Context,
        sourceUri: Uri,
        targetDir: File,
        fileName: String,
    ): CopyResult = MediaTransfers.copyMediaToPrivateDir(context, sourceUri, targetDir, fileName)

    @Synchronized
    @SuppressLint("NewApi")
    fun moveMediaWithReason(context: Context, from: Uri, to: Uri): MoveResult =
        MediaTransfers.moveMediaWithReason(context, from, to)

    fun renameMedia(context: Context, from: Uri, newName: String): RenameMediaResult =
        DocumentMediaOperations.renameMedia(context, from, newName)

    sealed class RenameMediaResult {
        data class Success(val name: String, val uri: Uri) : RenameMediaResult()
        data class NeedsAuth(
            val intentSender: IntentSender,
            val retryUri: Uri,
            val requestedName: String
        ) : RenameMediaResult()
        object AlreadyExists : RenameMediaResult()
        object Invalid : RenameMediaResult()
        data class Failed(val reason: String) : RenameMediaResult()
    }

    /**
     * 删除指定 uri 的媒体文件，返回结构化结果。
     * - File.delete 能删（私有目录 / 非 Q 公共目录）→ Success
     * - File.delete 删不掉 → 查 MediaStore 拿 content Uri 再 contentResolver.delete：
     *   Android 11+ 需授权时返回 NeedsAuth(createDeleteRequest 的 IntentSender)，交 Fragment 弹系统确认；
     *   其他失败 → Failed
     */
    fun deleteMedia(context: Context, uri: Uri): DeleteMediaResult =
        DocumentMediaOperations.deleteMedia(context, uri)

    /** Android 11+：一次授权删除多个公共 MediaStore URI。 */
    @RequiresApi(Build.VERSION_CODES.R)
    fun createBatchDeleteRequest(context: Context, uris: List<Uri>): IntentSender? =
        DocumentMediaOperations.createBatchDeleteRequest(context, uris)

    /** deleteMedia 的结构化结果。NeedsAuth 需由 Fragment 发起 IntentSender 系统授权。 */
    sealed class DeleteMediaResult {
        object Success : DeleteMediaResult()
        data class NeedsAuth(
            val intentSender: IntentSender,
            val retryUri: Uri?,
            val verificationUri: Uri = retryUri ?: Uri.EMPTY
        ) : DeleteMediaResult()
        object Failed : DeleteMediaResult()
    }

    sealed class UriExistence {
        object Exists : UriExistence()
        object NotFound : UriExistence()
        data class Unknown(val reason: String) : UriExistence()
    }

    fun isUriExists(context: Context, uri: Uri): Boolean = MediaUriAccess.isUriExists(context, uri)

    fun isUriDefinitelyAbsent(context: Context, uri: Uri): Boolean =
        MediaUriAccess.isUriDefinitelyAbsent(context, uri)

    fun uriExistence(context: Context, uri: Uri): UriExistence = MediaUriAccess.uriExistence(context, uri)

    fun getContentLength(context: Context, uri: Uri): Long = MediaUriAccess.getContentLength(context, uri)

    fun isFileApiSupportedByUri(context: Context, uri: Uri): Boolean =
        MediaUriAccess.isFileApiSupportedByUri(context, uri)

    internal fun migratePrivateDirectory(
        legacy: File,
        current: File,
        moveOperation: (File, File) -> Boolean = PrivateDirectoryMigration.move,
        copyOperation: (File, File) -> Boolean = PrivateDirectoryMigration.copy
    ) = PrivateDirectoryMigration.migratePrivateDirectory(legacy, current, moveOperation, copyOperation)

    internal fun listLegacyPublicFiles(): List<MediaEntry> = MediaCatalog.listLegacyPublicFiles()

    @RequiresApi(Build.VERSION_CODES.Q)
    fun findManagedPublicMediaUri(context: Context, displayName: String): Uri? =
        MediaCatalog.findManagedPublicMediaUri(context, displayName)
}

object FileNameCleaner {
    private const val MAX_FILE_NAME_LENGTH = 100
    private val illegalChars = intArrayOf(
        34,
        60,
        62,
        124,
        0,
        1,
        2,
        3,
        4,
        5,
        6,
        7,
        8,
        9,
        10,
        11,
        12,
        13,
        14,
        15,
        16,
        17,
        18,
        19,
        20,
        21,
        22,
        23,
        24,
        25,
        26,
        27,
        28,
        29,
        30,
        31,
        58,
        42,
        63,
        92,
        47
    )

    init {
        Arrays.sort(illegalChars)
    }

    fun cleanFileName(badFileName: String): String {
        val cleanName = StringBuilder()
        for (element in badFileName) {
            val c = element.code
            if (Arrays.binarySearch(illegalChars, c) < 0) {
                cleanName.append(c.toChar())
            }
        }
        var finalName = cleanName.toString()
            .replace(".mp3", "")
            .replace(".mp4", "")
            .replace("/", "").replace("\\", "")
            .replace(":", "")
            .replace("*", "")
            .replace("?", "")
            .replace("\"", "")
            .replace("`", "")
            .replace("\'", "")
            .replace("<", "")
            .replace(">", "")
            .replace(".", "_")
            .replace("|", "")
            .replace(Regex("\\s*-\\s*"), "-")
            .replace(" ", "_").trim()
        if (finalName.isEmpty()) {
            finalName = "Untitled"
        }

        if (finalName.length > MAX_FILE_NAME_LENGTH) {
            return finalName.substring(0, MAX_FILE_NAME_LENGTH)
        }

        return finalName
    }
}
