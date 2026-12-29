package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

/**
 * Tracks which verification run currently owns a media URL task.
 *
 * `doFinally` can run both on completion and on cancellation. Ownership checks ensure an
 * old/cancelled run never clears or dispatches work belonging to a newer run for the
 * same task URL.
 */
internal class VerifyRunOwnership {
    private val lock = Any()
    private var nextRunId = 0L
    private val activeRuns = mutableMapOf<String, Long>()

    /** Claims [taskUrl] for a new run; returns null when a run already owns it. */
    fun claim(taskUrl: String): Long? = synchronized(lock) {
        if (activeRuns.containsKey(taskUrl)) return null
        val runId = ++nextRunId
        activeRuns[taskUrl] = runId
        return runId
    }

    /** Releases [taskUrl] only when [runId] is still the active owner. */
    fun releaseIfOwner(taskUrl: String, runId: Long): Boolean = synchronized(lock) {
        if (activeRuns[taskUrl] != runId) return false
        activeRuns.remove(taskUrl)
        return true
    }

    fun isOwner(taskUrl: String, runId: Long): Boolean = synchronized(lock) {
        activeRuns[taskUrl] == runId
    }

    fun clear() = synchronized(lock) {
        activeRuns.clear()
    }
}
