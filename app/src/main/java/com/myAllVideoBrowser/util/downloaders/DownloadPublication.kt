package com.myAllVideoBrowser.util.downloaders

import android.content.Context
import androidx.core.net.toUri
import com.myAllVideoBrowser.util.DownloadedMediaValidator
import com.myAllVideoBrowser.util.ErrorLogRecorder
import com.myAllVideoBrowser.util.FileUtil
import java.io.File

/** Common publication path for HTTP and SuperX. No successful return before media validation. */
internal class DownloadPublication(
    private val context: Context,
    private val files: FileUtil,
    private val logger: DownloadTaskLogger,
    private val engine: String
) {
    class Published(val uri: String, val size: Long, val source: File, val target: File)
    class Failure(message: String) : Exception(message)

    /** Null means another execution won the conditional claim. No file was moved. */
    fun publish(
        writer: DownloadExecutionWriter, source: File, target: File, live: Boolean
    ): Published? {
        fun fail(message: String, detail: String? = null): Nothing {
            ErrorLogRecorder.recordPublicationFailure(
                engine = engine, taskId = writer.id, message = message, detail = detail, taskLogger = logger
            )
            throw Failure(message)
        }
        try {
            val directory = taskDirectory(files.tmpDir, writer.id)
            if (!source.isFile || !source.canonicalFile.startsWith(directory)) {
                fail("Downloaded source is not available for publication")
            }
            if (target.canonicalFile.parentFile != files.folderDir.canonicalFile) {
                fail("Invalid media destination")
            }
            if (!writer.beginPublication(source.absolutePath, target.absolutePath)) return null
            val moved = files.moveMediaWithReason(context, source.toUri(), target.toUri())
            if (!moved.ok) fail(moved.reason ?: "Error moving file", moved.detail)
            if (!files.isUriDefinitelyAbsent(context, source.toUri())) fail("Published source still exists")
            val uri = files.resolveMediaUri(context, target) ?: fail("Published media URI is missing")
            DownloadedMediaValidator.validate(context, uri, live)?.let { fail(it) }
            val size = files.getContentLength(context, uri)
            if (size <= 0) fail("Published media size is invalid")
            return Published(uri.toString(), size, source, target)
        } catch (failure: Failure) {
            throw failure
        } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail("Media publication failed", error.javaClass.simpleName)
        }
    }
}
