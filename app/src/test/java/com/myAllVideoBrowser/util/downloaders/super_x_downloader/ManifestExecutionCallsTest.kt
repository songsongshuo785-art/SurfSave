package com.myAllVideoBrowser.util.downloaders.super_x_downloader

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ManifestExecutionCallsTest {
    private val server = MockWebServer()
    private val base = OkHttpClient()
    private val owner = ManifestExecutionCalls()
    private val client = base.newBuilder().eventListener(owner).build()

    @Before fun start() = server.start()
    @After fun close() = server.shutdown()

    private fun request() = Request.Builder().url(server.url("/manifest")).build()

    @Test
    fun stopCancelsOpenResponseAfterRedirectWithoutCancelingOtherWorkers() {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/child"))
        server.enqueue(MockResponse().setBody("x".repeat(128 * 1024))
            .throttleBody(512, 30, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("second task"))
        val calls = mutableListOf<Call>()
        val url = server.url("/manifest").toString()

        ScopedHttpRequestExecutor.execute(client, url, emptyMap(), url, onCallCreated = {
            calls.add(it)
        }).use { response ->
            assertEquals(2, calls.size)
            val other = base.newCall(request())
            other.execute().use { independent ->
                owner.cancel()
                assertFalse(calls.first().isCanceled())
                assertTrue(calls.last().isCanceled())
                assertThrows(IOException::class.java) { response.body.bytes() }
                assertFalse(other.isCanceled())
                assertEquals("second task", independent.body.string())
            }
        }
    }

    @Test
    fun requestsCreatedAfterCancellationNeverStartAndCompletedOnesStayCompleted() {
        server.enqueue(MockResponse().setBody("done"))
        val finished = client.newCall(request())
        finished.execute().use { assertEquals("done", it.body.string()) }
        owner.cancel()
        owner.cancel()
        assertFalse(finished.isCanceled())
        val late = client.newCall(request())
        assertThrows(IOException::class.java) { late.execute().close() }
        assertTrue(late.isCanceled())
        assertEquals(1, server.requestCount)
    }
}
