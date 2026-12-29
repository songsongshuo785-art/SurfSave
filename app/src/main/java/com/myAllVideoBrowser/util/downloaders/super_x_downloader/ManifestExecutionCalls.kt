package com.myAllVideoBrowser.util.downloaders.super_x_downloader

import java.io.IOException
import okhttp3.Call
import okhttp3.EventListener

/**
 * This listener belongs to one Worker, including its child manifest and redirect requests.
 * The proxy client, connection pool and Dispatcher are shared with unrelated tasks.
 */
internal class ManifestExecutionCalls : EventListener() {
    private val active = mutableSetOf<Call>()
    private var stopped = false

    override fun callStart(call: Call) {
        val stopNow = synchronized(this) {
            if (!stopped) active.add(call)
            stopped
        }
        if (stopNow) call.cancel()
    }

    @Synchronized
    override fun callEnd(call: Call) {
        active.remove(call)
    }

    @Synchronized
    override fun callFailed(call: Call, ioe: IOException) {
        active.remove(call)
    }

    fun cancel() {
        val pending = synchronized(this) {
            stopped = true
            active.toList().also { active.clear() }
        }
        pending.forEach(Call::cancel)
    }
}
