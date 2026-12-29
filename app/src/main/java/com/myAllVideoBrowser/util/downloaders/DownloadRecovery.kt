package com.myAllVideoBrowser.util.downloaders

import android.content.Context
import androidx.work.WorkManager
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.repository.DownloadTransition
import com.myAllVideoBrowser.util.DownloadedMediaValidator
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.DownloaderActions
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import java.io.File
import java.util.concurrent.TimeUnit

internal fun taskDirectory(root: File, id: String): File {
    require(id.isNotBlank() && id != "." && id != ".." && '/' !in id && '\\' !in id)
    val directory = File(root.canonicalFile, id)
    require(directory.canonicalFile == directory) { "Invalid task directory" }
    return directory
}

/** Only the direct child belonging to the current task may be cleaned after a committed move. */
internal fun clearTaskDirectory(root: File, id: String, source: File? = null): Boolean {
    val directory = taskDirectory(root, id)
    if (source != null && !source.canonicalFile.startsWith(directory)) return false
    fun clear(file: File): Boolean {
        if (file.canonicalFile != file) return false
        if (file.isDirectory) {
            val children = file.listFiles() ?: return false
            if (!children.all(::clear)) return false
        }
        return file.delete() || !file.exists()
    }
    return clear(directory)
}

internal enum class ExecutionPresence { CURRENT, UNKNOWN, ABSENT }

/** An untagged live legacy worker cannot safely be distinguished from the current one. */
internal fun executionPresence(token: String, activeTags: List<Set<String>>): ExecutionPresence {
    val expected = DownloadWorkReference.executionTag(token)
    if (activeTags.any { expected in it }) return ExecutionPresence.CURRENT
    if (activeTags.any { tags ->
            token.isBlank() || tags.count { it.startsWith(DownloadWorkReference.EXECUTION_TAG_PREFIX) } != 1
        }
    ) return ExecutionPresence.UNKNOWN
    return ExecutionPresence.ABSENT
}

internal class DownloadRecovery(
    private val context: Context,
    private val files: FileUtil,
    private val logger: DownloadTaskLogger,
    private val query: (String) -> List<Set<String>> = { name ->
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(name)
            .get(10, TimeUnit.SECONDS).filterNot { it.state.isFinished }.map { it.tags }
    }
) {
    fun inspect(task: ProgressInfo): DownloadTransition? {
        if (!task.occupiesQueueSlot || task.id != task.videoInfo.id) return null
        return try {
            val presence = executionPresence(task.executionToken, query(task.videoInfo.id))
            if (presence != ExecutionPresence.ABSENT) return null
            // A separate stop-and-save worker may be publishing a local capture without a download.
            if (query(task.videoInfo.id + DownloaderActions.STOP_SAVE_ACTION).isNotEmpty()) return null
            decide(task)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            logger.warn(task.id, "Startup recovery deferred: ${error.javaClass.simpleName}")
            null
        }
    }

    private fun decide(task: ProgressInfo): DownloadTransition? {
        val state = task.downloadStatus
        return when (orphanRecoveryDecision(state)) {
            OrphanRecoveryDecision.MARK_PAUSED ->
                DownloadTransition(state, VideoTaskState.PAUSE, "Paused", task.queuedForLater)
            OrphanRecoveryDecision.MARK_CANCELED ->
                DownloadTransition(state, VideoTaskState.CANCELED, "Canceled")
            OrphanRecoveryDecision.MARK_ERROR -> recoverPublication(task)
            OrphanRecoveryDecision.RESUME -> {
                val dir = taskDirectory(files.tmpDir, task.id)
                when {
                    task.queuedForLater -> DownloadTransition(state, VideoTaskState.PAUSE, "Paused", true)
                    task.finalMediaUri.isNotBlank() || task.finalizationTarget.isNotBlank() ||
                        task.finalizationSource.isNotBlank() || dir.exists() && !dir.isDirectory ->
                        DownloadTransition(state, VideoTaskState.ERROR, "Conflicting download files")
                    dir.isDirectory && dir.listFiles() == null -> null
                    else -> DownloadTransition(state, VideoTaskState.PENDING, "Queued")
                }
            }
            OrphanRecoveryDecision.SKIP -> null
        }
    }

    fun recoverPublication(task: ProgressInfo): DownloadTransition {
        require(task.downloadStatus == VideoTaskState.FINALIZING)
        val failed = DownloadTransition(
            VideoTaskState.FINALIZING, VideoTaskState.ERROR, "Interrupted media publication"
        )
        if (task.executionToken.isBlank() || task.finalizationSource.isBlank() ||
            task.finalizationTarget.isBlank()
        ) return failed
        val source = File(task.finalizationSource)
        val target = File(task.finalizationTarget)
        val owned = taskDirectory(files.tmpDir, task.id)
        if (!source.isAbsolute || !source.canonicalFile.startsWith(owned) || source.exists() ||
            !target.isAbsolute || target.canonicalFile.parentFile != files.folderDir.canonicalFile
        ) return failed
        val uri = files.resolveMediaUri(context, target) ?: return failed
        if (DownloadedMediaValidator.validate(context, uri, task.isLive) != null) return failed
        val size = files.getContentLength(context, uri)
        if (size <= 0L) return failed
        return DownloadTransition(
            VideoTaskState.FINALIZING, VideoTaskState.SUCCESS, "Success",
            finalUri = uri.toString(), finalSize = size
        )
    }
}
