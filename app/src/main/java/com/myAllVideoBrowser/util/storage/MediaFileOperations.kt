package com.myAllVideoBrowser.util.storage

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.webkit.MimeTypeMap
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FileUtil.MoveResult
import com.myAllVideoBrowser.util.FileUtil.PublishResult
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Local file locking, scanner integration and structured operation failures. */
internal object MediaFileOperations {
    /** 构造失败 MoveResult：reason 为简洁原因（进 lastError），detail 为完整诊断报告（进任务/全局日志）。 */
    fun failMove(
        reason: String,
        contextDetail: String,
        throwable: Throwable? = null
    ): MoveResult {
        val stack = throwable?.let { "\n" + it.stackTraceToString() }.orEmpty()
        val timestamp =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val detail = "$timestamp\n[原因] $reason\n[现场] $contextDetail\n[堆栈] $stack"
        return MoveResult(false, reason, detail)
    }

    fun failPublish(
        reason: String,
        contextDetail: String,
        throwable: Throwable? = null
    ): PublishResult.Failed {
        val failed = failMove(reason, contextDetail, throwable)
        return PublishResult.Failed(
            reason = failed.reason ?: reason,
            detail = failed.detail.orEmpty()
        )
    }

    // WITHOUT LOCK EXISTS PROBABILITY OF CORRUPTED FILE AFTER renameTo()
    fun renameWithLock(sourceFile: File, targetFile: File): Boolean {
        if (!sourceFile.isFile || targetFile.exists()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Opening an existing channel also allows rename while locked on Windows JVMs.
                FileChannel.open(sourceFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)
                    .use { channel -> channel.lock().use { sourceFile.renameTo(targetFile) } }
            } else {
                RandomAccessFile(sourceFile, "rw").use { file ->
                    file.channel.lock().use { sourceFile.renameTo(targetFile) }
                }
            }
        } catch (error: Exception) {
            AppLogger.e("File rename failed: ${error.javaClass.simpleName}")
            false
        }
    }

    fun scanFile(context: Context, file: File) {
        try {
            val mimeType =
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension)

            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(file.absolutePath),
                arrayOf(mimeType),
                null
            )
        } catch (e: Exception) {
            AppLogger.e("Error triggering media scan ${e.message}")
        }
    }
}
