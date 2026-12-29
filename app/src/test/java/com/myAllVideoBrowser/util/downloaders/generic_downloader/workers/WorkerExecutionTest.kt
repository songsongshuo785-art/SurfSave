package com.myAllVideoBrowser.util.downloaders.generic_downloader.workers

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerExecutionTest {
    @Test
    fun onlyOneConcurrentCompletionAndOnlyOneRelease() = runBlocking {
        val execution = WorkerExecution<Int>()
        val releases = AtomicInteger()
        val winners = CopyOnWriteArrayList<Int>()
        val result = execution.run(
            onCancel = { error("unexpected cancel") }, release = { releases.incrementAndGet() }
        ) {
            assertTrue(execution.beginFinishing())
            assertFalse(execution.beginFinishing())
            coroutineScope {
                (1..32).map { n ->
                    async(Dispatchers.Default) { if (execution.complete(n)) winners.add(n) }
                }.awaitAll()
            }
        }
        assertEquals(listOf(result), winners)
        assertEquals(1, releases.get())
        assertTrue(execution.finishing)
        assertFalse(execution.complete(33))
    }

    @Test
    fun cancelWakesBlockingEngineAndWaitsForItsCleanupBeforeRelease() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val execution = WorkerExecution<Int>()
        val entered = CompletableDeferred<Unit>()
        val stopped = CountDownLatch(1)
        val running = launch {
            execution.run(
                onCancel = { events.add("stop"); stopped.countDown() },
                release = { events.add("release") }
            ) {
                entered.complete(Unit)
                check(stopped.await(5, TimeUnit.SECONDS))
                events.add("exit")
                assertFalse(execution.complete(1))
            }
        }
        withTimeout(10_000) {
            entered.await()
            running.cancelAndJoin()
        }
        assertTrue(running.isCancelled)
        assertEquals(listOf("stop", "exit", "release"), events)
        assertFalse(execution.complete(2))
    }

    @Test
    fun childCancellationDoesNotLeaveTheOwnerSuspended() {
        val calls = mutableListOf<String>()
        val execution = WorkerExecution<Unit>()
        val error = assertThrows(CancellationException::class.java) {
            runBlocking {
                withTimeout(5_000) {
                    execution.run({ calls.add("cancel") }, { calls.add("release") }) {
                        throw CancellationException("engine canceled")
                    }
                }
            }
        }
        assertEquals("engine canceled", error.message)
        assertEquals(listOf("cancel", "release"), calls)
    }

    @Test
    fun aWorkerThatReturnsWithoutAResultFailsInsteadOfWaitingForever() {
        val releases = AtomicInteger()
        val execution = WorkerExecution<Unit>()
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { execution.run({ error("unexpected cancel") }, { releases.incrementAndGet() }) {} }
        }
        assertTrue(error.message.orEmpty().contains("without a result"))
        assertEquals(1, releases.get())
        assertFalse(execution.complete(Unit))
    }

    @Test
    fun monitorsExitBeforeSuccessfulRelease() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val execution = WorkerExecution<String>()
        val result = execution.run({ error("unexpected cancel") }, { events.add("released") }) {
            coroutineScope {
                val started = CompletableDeferred<Unit>()
                val monitor = launch {
                    try {
                        started.complete(Unit)
                        awaitCancellation()
                    } finally {
                        events.add("monitor stopped")
                    }
                }
                started.await()
                execution.complete("retry")
                monitor.cancel()
            }
        }
        assertEquals("retry", result)
        assertEquals(listOf("monitor stopped", "released"), events)
    }

    @Test
    fun failuresPropagateAfterReleaseWithoutBecomingUserCancellation() {
        val failure = IOException("source")
        val releases = AtomicInteger()
        val error = assertThrows(IOException::class.java) {
            runBlocking {
                WorkerExecution<Unit>().run({ error("unexpected cancel") }, { releases.incrementAndGet() }) {
                    throw failure
                }
            }
        }
        // Coroutine stack-trace recovery can wrap a copy around the original exception.
        assertEquals(failure.message, error.message)
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === failure })
        assertEquals(1, releases.get())
    }
}
