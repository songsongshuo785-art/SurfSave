package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

/**
 * Tracks which verification run currently owns a media URL task, including the page
 * generation it belongs to.
 *
 * Task identity is the triple `(taskUrl, pageGeneration, runId)`:
 * - same URL + same page generation deduplicates in-flight work;
 * - same URL + a newer page generation takes over ownership from the stale run so the
 *   old task can never block or clear the new page's verification;
 * - a late event from an older page generation is rejected and can never replace a
 *   newer owner.
 *
 * `doFinally` can run both on completion and on cancellation. Ownership checks ensure an
 * old/cancelled run never clears or dispatches work belonging to a newer run for the
 * same task URL.
 */
internal class VerifyRunOwnership {
    sealed class ClaimResult {
        data class Granted(
            val runId: Long,
            val replacedRunId: Long? = null,
            val replacedPageGeneration: Long? = null
        ) : ClaimResult()

        data class Duplicate(
            val activeRunId: Long,
            val pageGeneration: Long
        ) : ClaimResult()

        data class Stale(
            val activeRunId: Long,
            val activePageGeneration: Long
        ) : ClaimResult()
    }

    private data class RunState(
        val runId: Long,
        val pageGeneration: Long
    )

    private val lock = Any()
    private var nextRunId = 0L
    private val activeRuns = mutableMapOf<String, RunState>()

    /**
     * Atomically claims or observes [taskUrl] for [pageGeneration]. No callbacks are
     * executed while the lock is held.
     */
    fun claim(taskUrl: String, pageGeneration: Long): ClaimResult = synchronized(lock) {
        val current = activeRuns[taskUrl]
        when {
            current == null -> {
                val runId = ++nextRunId
                activeRuns[taskUrl] = RunState(runId, pageGeneration)
                ClaimResult.Granted(runId)
            }

            current.pageGeneration < pageGeneration -> {
                val runId = ++nextRunId
                activeRuns[taskUrl] = RunState(runId, pageGeneration)
                ClaimResult.Granted(
                    runId = runId,
                    replacedRunId = current.runId,
                    replacedPageGeneration = current.pageGeneration
                )
            }

            current.pageGeneration == pageGeneration -> {
                ClaimResult.Duplicate(
                    activeRunId = current.runId,
                    pageGeneration = current.pageGeneration
                )
            }

            else -> {
                ClaimResult.Stale(
                    activeRunId = current.runId,
                    activePageGeneration = current.pageGeneration
                )
            }
        }
    }

    /** Releases [taskUrl] only when the full `(taskUrl, pageGeneration, runId)` identity matches. */
    fun releaseIfOwner(taskUrl: String, pageGeneration: Long, runId: Long): Boolean =
        synchronized(lock) {
            val current = activeRuns[taskUrl]
            if (current == null ||
                current.runId != runId ||
                current.pageGeneration != pageGeneration
            ) {
                return false
            }
            activeRuns.remove(taskUrl)
            return true
        }

    fun isOwner(taskUrl: String, pageGeneration: Long, runId: Long): Boolean =
        synchronized(lock) {
            val current = activeRuns[taskUrl]
            current?.runId == runId && current.pageGeneration == pageGeneration
        }

    fun clear() = synchronized(lock) {
        activeRuns.clear()
    }
}
