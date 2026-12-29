package com.myAllVideoBrowser.util.downloaders.generic_downloader.workers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope

/**
 * One execution per Worker. The owner can signal a blocking engine while its child is still in
 * download(), then waits for the engine and its children before releasing storage and credentials.
 */
internal class WorkerExecution<T : Any> {
    @Volatile
    var finishing = false
        private set

    private var closed = false
    private var result: T? = null

    @Synchronized
    fun beginFinishing(): Boolean {
        if (finishing) return false
        finishing = true
        return true
    }

    @Synchronized
    fun complete(value: T): Boolean {
        if (closed || result != null) return false
        finishing = true
        result = value
        return true
    }

    @Synchronized
    fun requireResult(): T = checkNotNull(result) { "Download engine returned without a result" }

    @Synchronized
    private fun close() {
        finishing = true
        closed = true
    }

    suspend fun run(
        onCancel: () -> Unit,
        release: () -> Unit,
        action: suspend () -> Unit
    ): T {
        try {
            return supervisorScope {
                val engine = async(Dispatchers.IO) {
                    action()
                    currentCoroutineContext().ensureActive()
                    requireResult()
                }
                try {
                    engine.await()
                } catch (cancelled: CancellationException) {
                    close()
                    try {
                        onCancel()
                    } catch (stopError: Exception) {
                        cancelled.addSuppressed(stopError)
                    }
                    throw cancelled
                }
            }
        } finally {
            close()
            release()
        }
    }
}
