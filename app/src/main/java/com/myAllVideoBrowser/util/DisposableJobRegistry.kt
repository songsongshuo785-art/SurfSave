package com.myAllVideoBrowser.util

import io.reactivex.rxjava3.disposables.Disposable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class DisposableJobRegistry {

    private val jobs = ConcurrentHashMap<String, JobHolder>()
    private val lock = Any()

    fun tryRegister(key: String, disposableFactory: (holder: JobHolder) -> Disposable): Boolean {
        val holder = JobHolder()

        synchronized(lock) {
            val existing = jobs[key]
            if (existing != null && !existing.isFinished()) {
                return false
            }
            jobs[key] = holder
        }

        val disposable = try {
            disposableFactory(holder)
        } catch (e: Exception) {
            synchronized(lock) { jobs.remove(key, holder) }
            throw e
        }

        val disposeNow = synchronized(lock) {
            if (holder.isCancelled() || jobs[key] !== holder) {
                jobs.remove(key, holder)
                true
            } else {
                holder.setDisposable(disposable)
                false
            }
        }
        if (disposeNow) disposable.dispose()
        return true
    }

    fun finish(key: String, holder: JobHolder) {
        jobs.remove(key, holder)
    }

    /**
     * Cancels and removes a single job by key. The cancel callback is invoked outside the
     * registry lock so synchronous disposal/doFinally chains can never re-enter locked state.
     */
    fun cancel(key: String) {
        val holder = synchronized(lock) { jobs.remove(key) }
        holder?.cancel()
    }

    fun cancelAll() {
        val snapshot = synchronized(lock) {
            jobs.values.toList().also { jobs.clear() }
        }
        // dispose can synchronously run doFinally and register work on another thread.
        snapshot.forEach { it.cancel() }
    }

    fun isRunning(key: String): Boolean {
        val holder = jobs[key]
        return holder != null && !holder.isFinished()
    }

    fun size(): Int = jobs.size

    class JobHolder {
        private val cancelled = AtomicBoolean(false)
        @Volatile
        private var disposable: Disposable? = null

        fun setDisposable(d: Disposable) {
            disposable = d
        }

        fun cancel() {
            cancelled.set(true)
            disposable?.dispose()
        }

        fun isCancelled(): Boolean = cancelled.get()

        fun isFinished(): Boolean = cancelled.get() || (disposable?.isDisposed == true)
    }
}
