package com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy

import android.app.Application
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.control.FileBasedDownloadController
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BaseUrlStreamTest {
    @get:Rule val folder = TemporaryFolder()

    private val server = MockWebServer()
    private val client = OkHttpClient()
    private lateinit var controller: FileBasedDownloadController
    private lateinit var output: File

    @Before fun start() {
        server.start()
        output = folder.root.resolve("dash_video_v1/video_stream.mp4")
        controller = FileBasedDownloadController(folder.root)
        controller.start()
    }

    @After fun close() {
        server.shutdown()
    }

    private suspend fun transfer() {
        downloadBaseUrlStream(
            client, 1, server.url("/video").toString(), folder.root, DashBaseUrlTrack.VIDEO, emptyMap(),
            server.url("/manifest").toString(), controller
        ) { _, _ -> }
    }

    private fun enqueue(slow: Boolean = false): String {
        val data = if (slow) "d".repeat(128 * 1024) else "complete stream"
        repeat(2) { server.enqueue(MockResponse().setBody(data)) }
        val response = MockResponse().setBody(data)
        if (slow) response.throttleBody(512, 25, TimeUnit.MILLISECONDS)
        server.enqueue(response)
        return data
    }

    @Test fun completedTransferDoesNotWaitForAnUnboundedMonitor() = runBlocking {
        val data = enqueue()
        withTimeout(10_000) { transfer() }
        assertArrayEquals(data.toByteArray(Charsets.UTF_8), output.readBytes())
        assertEquals(3, server.requestCount)
        assertFalse(controller.isInterrupted())
    }

    @Test fun transportFailureReachesTheCallerWithoutWaitingForAnInterruption() {
        server.enqueue(MockResponse().setResponseCode(503))
        val error = assertThrows(IOException::class.java) {
            runBlocking { withTimeout(10_000) { transfer() } }
        }
        assertTrue(error.message.orEmpty().contains("503"))
        assertEquals(1, server.requestCount)
        assertFalse(controller.isInterrupted())
    }

    @Test fun existingPauseIsNotClearedByTheTransfer() {
        controller.requestPause()
        assertThrows(CancellationException::class.java) { runBlocking { transfer() } }
        assertEquals(0, server.requestCount)
        assertTrue(controller.isPauseRequested())
    }

    @Test fun cancelingWorkerLeavesPartialOutputWithoutWritingAUserFlag() = runBlocking {
        enqueue(slow = true)
        supervisorScope {
            val download = async(Dispatchers.IO) { transfer() }
            withTimeout(10_000) {
                while (!output.isFile || output.length() <= 0L) delay(10)
                download.cancelAndJoin()
            }
            assertTrue(download.isCancelled)
            assertFalse(controller.isInterrupted())
            assertTrue(output.length() in 1L until 128L * 1024L)
        }
    }

    @Test fun userCancelPreservesSiblingFilesForTheExecutionOwnerToClean() = runBlocking {
        enqueue(slow = true)
        val sibling = folder.newFile("audio_stream.mp4")
        supervisorScope {
            val download = async(Dispatchers.IO) { transfer() }
            withTimeout(10_000) {
                while (!output.isFile || output.length() <= 0L) delay(10)
                controller.requestCancel()
                download.join()
            }
            assertTrue(download.isCancelled)
            assertTrue(controller.isCancelRequested())
            assertTrue(sibling.isFile)
        }
    }
}
