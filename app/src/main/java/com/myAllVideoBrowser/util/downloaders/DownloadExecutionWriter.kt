package com.myAllVideoBrowser.util.downloaders

import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.repository.DownloadCheckpoint
import com.myAllVideoBrowser.data.repository.DownloadTransition
import com.myAllVideoBrowser.data.repository.ProgressRepository
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

internal fun Int.accepted(): Boolean {
    check(this in 0..1) { "Download mutation affected $this rows" }
    return this == 1
}

/**
 * One writer per Worker invocation. Room is the authority even on a process restart.
 * Keep only scalars from the initial snapshot. No Activity, credentials or mutable entity.
 */
internal class DownloadExecutionWriter(
    private val repository: ProgressRepository,
    task: ProgressInfo,
    private val logPath: String,
    private val elapsedMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
) {
    val id = task.id
    val token = task.executionToken
    private var latest = DownloadCheckpoint(
        task.progressDownloaded, task.progressTotal, task.fragmentsDownloaded, task.fragmentsTotal,
        task.isLive, VideoTaskState.PREPARE, task.infoLine
    )
    private var writtenAt: Long? = null
    private var dirty = false
    private var closed = false
    private var publishing = false

    /** True only for a persisted sample. Throttled callbacks must not send notifications. */
    @Synchronized
    fun checkpoint(
        downloaded: Long? = null,
        total: Long? = null,
        status: Int = VideoTaskState.DOWNLOADING,
        info: String = "",
        live: Boolean = false,
        fragments: Int? = null,
        fragmentCount: Int? = null,
        force: Boolean = false
    ): Boolean {
        if (closed || publishing) return false
        val phaseChanged = latest.status != status
        latest = DownloadCheckpoint(
            downloaded?.takeIf { it >= 0 } ?: latest.downloaded,
            total?.takeIf { it >= 0 } ?: latest.total,
            fragments ?: latest.fragments, fragmentCount ?: latest.fragmentCount,
            latest.live || live, status, DownloadTaskLogger.redact(info)
        )
        dirty = true
        val last = writtenAt
        if (!force && !phaseChanged && last != null && elapsedMs() - last < 1_000L) return false
        return flush()
    }

    @Synchronized
    fun flush(): Boolean {
        if (closed) return false
        if (!dirty) return true
        val accepted = repository.checkpointExecution(
            id, token, latest, System.currentTimeMillis(), logPath
        ).accepted()
        dirty = false
        writtenAt = elapsedMs()
        if (!accepted) closed = true
        return accepted
    }

    @Synchronized
    fun beginPublication(source: String, target: String): Boolean {
        if (publishing || !flush()) return false
        require(source.isNotBlank() && target.isNotBlank())
        // This existing CAS accepts only active executions or an explicit stop-and-save.
        publishing = repository.claimYtDlpFinalization(id, token, source, target).accepted()
        if (!publishing) closed = true
        return publishing
    }

    @Synchronized
    fun finish(status: Int, info: String, uri: String = "", size: Long = 0): Boolean {
        if (!flush()) return false
        val expected = if (publishing) VideoTaskState.FINALIZING else null
        val change = DownloadTransition(expected, status, DownloadTaskLogger.redact(info),
            finalUri = uri, finalSize = size)
        val committed = repository.transitionExecution(id, token, change, logPath).accepted()
        closed = true
        return committed
    }

    @Synchronized
    fun close() {
        try {
            flush()
        } finally {
            closed = true
        }
    }
}

/** The queue flushes callbacks before changing the state that makes further writes illegal. */
internal class DownloadExecutionWriters {
    private class Owner(val writer: DownloadExecutionWriter) {
        val released = CompletableDeferred<Unit>()
    }

    private val active = mutableMapOf<String, Owner>()

    /** Null means acquired. Contenders wait outside both locks until actual engine shutdown. */
    @Synchronized
    fun attach(writer: DownloadExecutionWriter): Deferred<Unit>? {
        val previous = active[writer.id]
        if (previous != null) return previous.released
        active[writer.id] = Owner(writer)
        return null
    }

    fun detach(writer: DownloadExecutionWriter) {
        try {
            writer.close()
        } finally {
            val owner = synchronized(this) {
                if (active[writer.id]?.writer === writer) active.remove(writer.id) else null
            }
            owner?.released?.complete(Unit)
        }
    }

    @Synchronized
    fun owns(task: ProgressInfo): Boolean = active[task.id]?.writer?.token == task.executionToken

    @Synchronized
    fun checkpoint(task: ProgressInfo) {
        active[task.id]?.writer?.takeIf { it.token == task.executionToken }?.flush()
    }
}
