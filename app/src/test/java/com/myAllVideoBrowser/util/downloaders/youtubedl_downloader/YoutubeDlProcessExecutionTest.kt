package com.myAllVideoBrowser.util.downloaders.youtubedl_downloader

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeDlProcessExecutionTest {
    @Test
    fun cancellationInterruptsBlockedCommandEvenBeforeProcessRegistration() = runBlocking {
        val process = YoutubeDlProcessExecution()
        val entered = CompletableDeferred<Unit>()
        val interrupted = AtomicBoolean()
        val samplerStarted = CompletableDeferred<Unit>()
        val samplerFinished = AtomicBoolean()
        val stops = mutableListOf<String>()
        process.stopActive { stops.add(it) }
        val execution = launch(Dispatchers.IO) {
            process.execute("current", monitor = {
                try {
                    samplerStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    samplerFinished.set(true)
                }
            }) {
                entered.complete(Unit)
                try {
                    CountDownLatch(1).await(10, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    interrupted.set(true)
                    throw e
                }
            }
        }
        withTimeout(5_000) {
            entered.await()
            samplerStarted.await()
            process.stopActive { stops.add(it) }
            execution.cancelAndJoin()
        }
        process.stopActive { stops.add(it) }
        assertTrue(interrupted.get())
        assertTrue(samplerFinished.get())
        assertEquals(listOf("current"), stops)
    }

    @Test
    fun successfulCommandJoinsTheSamplerBeforeReturning() = runBlocking {
        val process = YoutubeDlProcessExecution()
        val started = CountDownLatch(1)
        val finished = AtomicBoolean()
        val value = async(Dispatchers.IO) {
            process.execute("id", monitor = {
                try {
                    started.countDown()
                    awaitCancellation()
                } finally {
                    finished.set(true)
                }
            }) {
                check(started.await(5, TimeUnit.SECONDS))
                1
            }
        }
        assertEquals(1, withTimeout(10_000) { value.await() })
        assertTrue(finished.get())
        process.stopActive { error("command already returned") }
    }

    @Test
    fun engineErrorReleasesOwnershipAndPropagates() {
        val process = YoutubeDlProcessExecution()
        val error = IOException("engine stopped")
        val failure = assertThrows(IOException::class.java) {
            runBlocking(Dispatchers.IO) {
                process.execute<Unit>("id", { awaitCancellation() }) { throw error }
            }
        }
        // Coroutine stack-trace recovery can wrap a copy around the original exception.
        assertEquals(error.message, failure.message)
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === error })
        process.stopActive { error("command already failed") }
    }
}
