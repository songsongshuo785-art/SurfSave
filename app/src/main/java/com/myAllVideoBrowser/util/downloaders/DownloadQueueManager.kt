package com.myAllVideoBrowser.util.downloaders

import com.myAllVideoBrowser.DLApplication
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.repository.DownloadTransition
import com.myAllVideoBrowser.data.repository.ProgressRepository
import com.myAllVideoBrowser.util.DownloadFilenameTemplate
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.VideoFormatUi
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.youtubedl_downloader.YoutubeDlRetryAction
import com.myAllVideoBrowser.util.downloaders.youtubedl_downloader.YoutubeDlStopReason
import com.myAllVideoBrowser.util.downloaders.youtubedl_downloader.youtubeDlRetryAction
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Singleton
class DownloadQueueManager @Inject constructor(
    private val application: DLApplication,
    private val progressRepository: ProgressRepository,
    private val sharedPrefHelper: SharedPrefHelper,
    private val fileUtil: FileUtil,
    private val engineRouter: DownloadEngineRouter,
    private val taskLogger: DownloadTaskLogger
) {
    internal val writers = DownloadExecutionWriters()

    private fun transition(task: ProgressInfo, change: DownloadTransition): Boolean =
        progressRepository.transitionExecution(
            task.id, task.executionToken, change, task.logPath.ifBlank { taskLogger.logPath(task.id) }
        ).accepted()

    sealed class EnqueueResult {
        data class Accepted(val task: ProgressInfo, val startedNow: Boolean) : EnqueueResult()
        data class Duplicate(
            val existing: ProgressInfo,
            val incoming: VideoInfo,
            val messageRes: Int
        ) : EnqueueResult()
        data class Rejected(val messageRes: Int) : EnqueueResult()
    }

    @Synchronized
    fun enqueue(
        videoInfo: VideoInfo,
        force: Boolean = false,
        filenameContext: DownloadFilenameTemplate.Context = DownloadFilenameTemplate.Context()
    ): EnqueueResult {
        val templatedInfo = applyFilenameTemplate(videoInfo, filenameContext)
        val fingerprint = DownloadFingerprint.fromVideoInfo(templatedInfo)
        if (!force) {
            progressRepository.findDuplicateByFingerprint(fingerprint)?.let { existing ->
                taskLogger.info(existing.id, "Duplicate download rejected")
                return EnqueueResult.Duplicate(
                    existing = existing,
                    incoming = templatedInfo,
                    messageRes = R.string.download_duplicate_active
                )
            }
        }
        if (!force && fileUtil.hasDownloadWithName(application, templatedInfo.name)) {
            return EnqueueResult.Rejected(R.string.download_duplicate_file)
        }

        val allTasks = progressRepository.getProgressInfosOnce()
        val taskVideoInfo = if (force) {
            templatedInfo.copy(id = "${templatedInfo.id}-${UUID.randomUUID()}")
        } else {
            templatedInfo
        }
        val now = System.currentTimeMillis()
        val task = ProgressInfo(
            id = taskVideoInfo.id,
            downloadId = taskVideoInfo.id.hashCode().toLong(),
            videoInfo = taskVideoInfo,
            downloadStatus = VideoTaskState.PENDING,
            isM3u8 = taskVideoInfo.isM3u8,
            queuePosition = nextQueuePosition(allTasks),
            queuedAt = now,
            downloadFingerprint = fingerprint,
            logPath = taskLogger.logPath(taskVideoInfo.id)
        )

        progressRepository.saveProgressInfo(task)
        taskLogger.info(task.id, "Queued download")
        val started = scheduleNextLocked().any { it.id == task.id }
        return EnqueueResult.Accepted(task, started)
    }

    @Synchronized
    fun scheduleNext(): List<ProgressInfo> = scheduleNextLocked()

    @Synchronized
    fun pause(taskId: String) = pauseOrDefer(taskId, false)

    @Synchronized
    fun markLater(taskId: String) = pauseOrDefer(taskId, true)

    private fun pauseOrDefer(taskId: String, later: Boolean) {
        val task = progressRepository.getProgressInfoById(taskId) ?: return
        if (!task.isActive && task.downloadStatus !in setOf(VideoTaskState.PENDING, VideoTaskState.PAUSE)) return
        writers.checkpoint(task)
        val logPath = task.logPath.ifBlank { taskLogger.logPath(taskId) }
        if (task.isYtDlpTask && task.isActive) {
            if (progressRepository.requestYtDlpPause(
                    taskId, task.executionToken, YoutubeDlStopReason.PAUSE, later,
                    if (later) "Saving for later" else "Pausing", logPath
                ).accepted()
            ) {
                taskLogger.info(task.id, "Pause requested for yt-dlp execution later=$later")
                progressRepository.getProgressInfoById(taskId)?.let {
                    runEngineControl(it, "pause") { engineRouter.pause(application, it) }
                }
            }
            return
        }

        val info = if (later) "Saved for later" else "Paused"
        val expected = task.downloadStatus.takeUnless { task.isActive }
        if (!transition(task, DownloadTransition(expected, VideoTaskState.PAUSE, info, later))) return
        taskLogger.info(task.id, info)
        if (task.isActive) {
            val paused = task.copy(
                downloadStatus = VideoTaskState.PAUSE, queuedForLater = later, infoLine = info, logPath = logPath
            )
            runEngineControl(paused, "pause") { engineRouter.pause(application, paused) }
        }
        scheduleNextLocked()
    }

    @Synchronized
    fun resume(taskId: String) {
        val task = progressRepository.getProgressInfoById(taskId) ?: return
        val allTasks = progressRepository.getProgressInfosOnce()
        val newPosition = task.queuePosition.takeIf { it > 0 } ?: nextQueuePosition(allTasks)
        if (task.isYtDlpTask) {
            val logPath = task.logPath.ifBlank { taskLogger.logPath(taskId) }
            val publishedTargetExists = task.finalizationTarget.isNotBlank() && runCatching {
                fileUtil.resolveMediaUri(application, File(task.finalizationTarget)) != null
            }.onFailure { error ->
                taskLogger.warn(
                    task.id,
                    "Unable to inspect the previous yt-dlp publication target; " +
                        "retry will use the remaining source or requeue the download",
                    error
                )
            }.getOrDefault(false)
            if (youtubeDlRetryAction(task, publishedTargetExists) ==
                YoutubeDlRetryAction.RETRY_PUBLICATION
            ) {
                val claimed = progressRepository.retryYtDlpFinalization(
                    taskId,
                    task.executionToken,
                    logPath
                )
                check(claimed in 0..1) { "yt-dlp publication retry updated $claimed rows" }
                if (claimed == 1) {
                    taskLogger.info(task.id, "Retrying publication from existing downloaded media")
                    progressRepository.getProgressInfoById(task.id)?.let {
                        engineRouter.recoverFinalization(application, it)
                    }
                }
                return
            }
        }

        // The existing resume CAS clears the previous execution token and stale publication paths.
        if (progressRepository.resumeYtDlp(
                taskId, newPosition, task.logPath.ifBlank { taskLogger.logPath(taskId) }
            ).accepted()
        ) {
            taskLogger.info(task.id, "Resumed download into queue")
            scheduleNextLocked()
        }
    }

    @Synchronized
    fun cancel(taskId: String, removeFile: Boolean) {
        val task = progressRepository.getProgressInfoById(taskId) ?: return
        if (task.downloadStatus == VideoTaskState.FINALIZING) return
        writers.checkpoint(task)
        taskLogger.info(task.id, "Canceled download removeFile=$removeFile")
        if (task.isYtDlpTask) {
            val token = task.executionToken.ifBlank { UUID.randomUUID().toString() }
            if (progressRepository.requestYtDlpCancel(
                    task.id,
                    task.executionToken,
                    token,
                    removeFile,
                    task.logPath.ifBlank { taskLogger.logPath(task.id) }
                ) == 1
            ) {
                progressRepository.getProgressInfoById(task.id)?.let {
                    runEngineControl(it, "cancel") { engineRouter.cancel(application, it, removeFile) }
                }
            }
            return
        }
        val expected = task.downloadStatus.takeUnless { task.isActive }
        if (!transition(task, DownloadTransition(expected, VideoTaskState.CANCELED, "Canceled"))) return
        if (task.isActive || task.downloadStatus == VideoTaskState.PAUSE) {
            runEngineControl(task, "cancel") { engineRouter.cancel(application, task, removeFile) }
        }
        progressRepository.deleteCommittedYtDlpCanceled(task.id, task.executionToken).accepted()
        scheduleNextLocked()
    }

    /** REPLACE can start a new Worker before the previous one has released its file handles. */
    internal suspend fun acquireWriter(task: ProgressInfo): DownloadExecutionWriter? {
        while (true) {
            currentCoroutineContext().ensureActive()
            val previous = synchronized(this) {
                val current = progressRepository.getProgressInfoById(task.id) ?: return null
                if (current.executionToken != task.executionToken || !current.isActive ||
                    current.stopReason != 0 || current.engineKind != task.engineKind
                ) return null
                val writer = DownloadExecutionWriter(
                    progressRepository, current, current.logPath.ifBlank { taskLogger.logPath(current.id) }
                )
                writers.attach(writer) ?: return writer
            }
            // Control workers must stay free to request a pause or cancellation while we wait.
            previous.await()
        }
    }

    @Synchronized
    internal fun withActiveExecution(taskId: String, token: String, action: () -> Unit): Boolean {
        val row = progressRepository.getProgressInfoById(taskId) ?: return false
        if (row.executionToken != token || !row.isActive || row.stopReason != 0) return false
        action()
        return true
    }

    @Synchronized
    internal fun withPausedExecution(taskId: String, token: String, action: () -> Unit): Boolean {
        val row = progressRepository.getProgressInfoById(taskId) ?: return false
        if (row.executionToken != token || row.downloadStatus != VideoTaskState.PAUSE) return false
        action()
        return true
    }

    /** Do not let delayed file controls affect a re-created task with the same ID. */
    @Synchronized
    internal fun withCanceledExecution(taskId: String, token: String, action: () -> Unit) {
        val row = progressRepository.getProgressInfoById(taskId)
        if (row == null || row.executionToken == token && row.downloadStatus == VideoTaskState.CANCELED) {
            action()
        }
    }

    @Synchronized
    fun stopAndSave(taskId: String) {
        val task = progressRepository.getProgressInfoById(taskId) ?: return
        writers.checkpoint(task)
        taskLogger.info(task.id, "Stop and save requested")
        if (task.isYtDlpTask) {
            val logPath = task.logPath.ifBlank { taskLogger.logPath(task.id) }
            if (task.isActive && progressRepository.requestYtDlpPause(
                    task.id,
                    task.executionToken,
                    YoutubeDlStopReason.STOP_AND_SAVE,
                    false,
                    "Stopping and saving",
                    logPath
                ) == 1
            ) {
                progressRepository.getProgressInfoById(task.id)?.let {
                    runEngineControl(it, "stop-and-save") { engineRouter.stopAndSave(application, it) }
                }
            }
            return
        }
        runEngineControl(task, "stop-and-save") { engineRouter.stopAndSave(application, task) }
    }

    @Synchronized
    fun moveUp(taskId: String) {
        moveBy(taskId, -1)
    }

    @Synchronized
    fun moveDown(taskId: String) {
        moveBy(taskId, 1)
    }

    @Synchronized
    fun moveToTop(taskId: String) {
        val allTasks = normalizeQueuePositions(progressRepository.getProgressInfosOnce())
        val movable = allTasks.filter { it.canMoveInQueue }.queueSorted()
        val target = movable.firstOrNull { it.id == taskId } ?: return
        val reordered = listOf(target) + movable.filterNot { it.id == taskId }
        saveReordered(reordered)
        taskLogger.info(taskId, "Moved download to top")
    }

    @Synchronized
    fun onTaskTerminal(taskId: String, taskState: Int, errorMessage: String? = null) {
        // Compatibility for pre-token integrations. Never overwrite a freshly claimed row.
        val task = progressRepository.getProgressInfoById(taskId) ?: return
        if (task.executionToken.isNotEmpty()) return
        if (taskState != VideoTaskState.PAUSE && !taskState.isTerminal()) return
        if (task.downloadStatus != taskState) {
            if (!task.isActive || taskState == VideoTaskState.SUCCESS) return
            val message = DownloadTaskLogger.redact(errorMessage.orEmpty().ifBlank { task.infoLine })
            if (!transition(task, DownloadTransition(null, taskState, message))) return
        }
        scheduleNextLocked()
    }

    @Synchronized
    fun onExecutionCommitted() {
        scheduleNextLocked()
    }

    fun onYtDlpTerminal() = onExecutionCommitted()

    /**
     * 控制类动作（pause / cancel / stop-and-save / mark-later）不得因为数据损坏把界面炸掉。
     *
     * 这些调用点在引入 `SelectedFormatSelector` 的 fail-fast 之前是不可能抛的（旧代码直接 `formats.first()`），
     * 而且它们不是下载入口，选错清晰度的代价不存在；所以失败只记日志 + 按用户意图推进状态，
     * 不静默吞：异常带 taskId 进 `DownloadTaskLogger`，用户在错误详情里能看到。
     * 真正的下载入口（[scheduleNextLocked] 里的 start/resume）仍然保持 fail fast → ERROR。
     */
    private fun runEngineControl(task: ProgressInfo, action: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            taskLogger.error(task.id, "Engine control $action failed", error)
        }
    }

    /**
     * 启动对账：处理「Room 里状态是 ACTIVE，但已经没有对应 Worker」的遗留任务。
     *
     * 死档的根因：升级/覆盖安装把下载进程干掉后，这些行会永久停在
     * PREPARE/START/DOWNLOADING/PROXYREADY/...；而 [scheduleNextLocked] 只挑 PENDING，
     * 于是它们既不会再被调度，又一直占着并发槽位（任务不动、新任务也进不来）。
     *
     * 只负责 Custom / SuperX：yt-dlp 由 YoutubeDlRecoveryCoordinator 对账，
     * 两处都启动同一个任务会互相 REPLACE 掉正在跑的 Worker。
     *
     * @return 实际放回队列（PENDING）的任务 id。
     */
    @Synchronized
    fun reconcileOrphans(): List<String> {
        val recovery = DownloadRecovery(application, fileUtil, taskLogger)
        val resumed = mutableListOf<String>()
        var changed = false
        progressRepository.getProgressInfosOnce()
            .filter { it.occupiesQueueSlot && it.engineKind != DownloadEngineKind.YTDLP }
            .forEach { task ->
                val change = recovery.inspect(task) ?: return@forEach
                if (!transition(task, change)) return@forEach
                changed = true
                if (change.status == VideoTaskState.PENDING) resumed += task.id
                if (change.status.isFailure()) {
                    taskLogger.error(task.id, change.info)
                } else {
                    taskLogger.info(task.id, "Startup recovery status=${change.status}")
                }
            }
        if (changed) scheduleNextLocked()
        return resumed
    }

    /** WorkManager may re-dispatch a worker that died between file publication and Room commit. */
    @Synchronized
    internal fun recoverRedispatchedPublication(task: ProgressInfo) {
        if (task.isYtDlpTask || writers.owns(task) || task.downloadStatus != VideoTaskState.FINALIZING) return
        val result = DownloadRecovery(application, fileUtil, taskLogger).recoverPublication(task)
        if (transition(task, result)) {
            taskLogger.info(task.id, "Recovered re-dispatched publication status=${result.status}")
            scheduleNextLocked()
        }
    }

    private fun scheduleNextLocked(): List<ProgressInfo> {
        val allTasks = progressRepository.getProgressInfosOnce()
        val activeCount = allTasks.count { it.occupiesQueueSlot }
        val openSlots = (sharedPrefHelper.getMaxConcurrentDownloads() - activeCount).coerceAtLeast(0)
        if (openSlots == 0) {
            return emptyList()
        }

        val nextTasks = allTasks
            .filter { it.downloadStatus == VideoTaskState.PENDING && !it.queuedForLater }
            .queueSorted()
        val now = System.currentTimeMillis()
        var remaining = openSlots
        val startedSuccessfully = mutableListOf<ProgressInfo>()
        for (task in nextTasks) {
            if (remaining == 0) break
            val shouldResume = task.startedAt > 0L ||
                task.progressDownloaded > 0L ||
                task.progressTotal > 0L
            val logPath = task.logPath.ifBlank { taskLogger.logPath(task.id) }
            val token = UUID.randomUUID().toString()
            if (!progressRepository.claimYtDlpExecution(task.id, token, now, logPath).accepted()) {
                continue
            }
            val started = progressRepository.getProgressInfoById(task.id)
                ?.takeIf { it.executionToken == token && it.isActive } ?: continue
            taskLogger.info(started.id, if (shouldResume) "Resuming queued download" else "Starting queued download")
            try {
                if (shouldResume) {
                    engineRouter.resume(application, started)
                } else {
                    engineRouter.start(application, started)
                }
                startedSuccessfully += started
                remaining--
            } catch (e: Throwable) {
                taskLogger.error(started.id, "Failed to start download", e)
                val error = DownloadTaskLogger.redact("Failed to start: ${e.message ?: "unknown"}")
                if (!progressRepository.commitYtDlpError(
                        started.id, started.executionToken, System.currentTimeMillis(), error
                    ).accepted()
                ) {
                    // A control or new owner won. It still owns the slot until its own terminal path.
                    remaining--
                }
            }
        }
        return startedSuccessfully
    }

    private fun applyFilenameTemplate(
        videoInfo: VideoInfo,
        filenameContext: DownloadFilenameTemplate.Context
    ): VideoInfo {
        val selectedFormat = VideoFormatUi.sortFormats(videoInfo, videoInfo.formats.formats).firstOrNull()
        return DownloadFilenameTemplate.apply(
            videoInfo = videoInfo,
            template = sharedPrefHelper.getDownloadFilenameTemplate(),
            selectedFormat = selectedFormat,
            context = filenameContext
        )
    }

    private fun moveBy(taskId: String, direction: Int) {
        val allTasks = normalizeQueuePositions(progressRepository.getProgressInfosOnce())
        val movable = allTasks.filter { it.canMoveInQueue }.queueSorted()
        val index = movable.indexOfFirst { it.id == taskId }
        val newIndex = index + direction
        if (index == -1 || newIndex !in movable.indices) {
            return
        }

        val reordered = movable.toMutableList().also { list ->
            val item = list.removeAt(index)
            list.add(newIndex, item)
        }
        saveReordered(reordered)
        taskLogger.info(taskId, if (direction < 0) "Moved download up" else "Moved download down")
    }

    private fun normalizeQueuePositions(tasks: List<ProgressInfo>): List<ProgressInfo> {
        val movable = tasks.filter { it.canMoveInQueue }.queueSorted()
        if (movable.all { it.queuePosition > 0 }) {
            return tasks
        }
        // 只更新 movable 的 queuePosition 列，避免整行 REPLACE 覆盖 Worker 正在写的进度
        movable.forEachIndexed { index, task ->
            progressRepository.updateQueuePosition(task.id, (index + 1).toLong())
        }
        val byId = movable.mapIndexed { index, task ->
            task.id to task.copy(queuePosition = (index + 1).toLong())
        }.toMap()
        return tasks.map { byId[it.id] ?: it }
    }

    private fun saveReordered(reordered: List<ProgressInfo>) {
        // 只更新 queuePosition 列，不覆盖进度等其它列
        reordered.forEachIndexed { index, task ->
            progressRepository.updateQueuePosition(task.id, (index + 1).toLong())
        }
    }

    private fun nextQueuePosition(tasks: List<ProgressInfo>): Long {
        return (tasks.maxOfOrNull { it.queuePosition } ?: 0L) + 1L
    }

    private val ProgressInfo.engineKind: DownloadEngineKind
        get() = DownloadEngineKindResolver.kindOf(this)

    private val ProgressInfo.isYtDlpTask: Boolean
        get() = engineKind == DownloadEngineKind.YTDLP

    private fun List<ProgressInfo>.queueSorted(): List<ProgressInfo> {
        return sortedWith(
            compareBy<ProgressInfo> { if (it.queuePosition > 0) it.queuePosition else Long.MAX_VALUE }
                .thenBy { it.queuedAt }
                .thenBy { it.id }
        )
    }

    private fun Int.isFailure(): Boolean = this == VideoTaskState.ERROR || this == VideoTaskState.ENOSPC

    private fun Int.isTerminal(): Boolean =
        this == VideoTaskState.SUCCESS ||
            this == VideoTaskState.ERROR ||
            this == VideoTaskState.ENOSPC ||
            this == VideoTaskState.CANCELED

}
