package com.myAllVideoBrowser.util.downloaders.youtubedl_downloader

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/** A stop applies only to a command started by this Worker, never to a stale control request. */
internal class YoutubeDlProcessExecution {
    @Volatile
    private var runningKey: String? = null

    suspend fun <T> execute(key: String, monitor: suspend () -> Unit, command: () -> T): T =
        coroutineScope {
            require(key.isNotBlank())
            val sampler = launch { monitor() }
            try {
                // execute() handles InterruptedException by destroying its own child process.
                // This also covers cancellation before the library publishes the process ID.
                runInterruptible {
                    runningKey = key
                    try {
                        command()
                    } finally {
                        runningKey = null
                    }
                }
            } finally {
                sampler.cancel()
            }
        }

    fun stopActive(stop: (String) -> Unit) {
        runningKey?.let(stop)
    }
}
