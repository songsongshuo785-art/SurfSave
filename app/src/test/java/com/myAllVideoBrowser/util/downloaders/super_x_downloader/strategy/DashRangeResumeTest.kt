package com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy

import android.app.Application
import com.google.gson.Gson
import com.myAllVideoBrowser.util.downloaders.custom_downloader.DashRangeResume
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.control.FileBasedDownloadController
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.DashBaseUrlTrack.AUDIO
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.strategy.DashBaseUrlTrack.VIDEO
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
class DashRangeResumeTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private lateinit var controller: FileBasedDownloadController
    private val root get() = folder.root.canonicalFile
    private val etag = "\"version-1\""
    private val requested = CopyOnWriteArrayList<String>()
    private val video = "0123456789ABCDEF"
    private val audio = "abcdefghijklmnop"
    private val tracks = listOf(VIDEO, AUDIO)

    @Before fun start() {
        server.start()
        controller = FileBasedDownloadController(root)
        controller.start()
    }

    @After fun stop() = server.shutdown()

    private fun url(track: DashBaseUrlTrack) = server.url("/${track.media}").toString()

    private suspend fun fetch(track: DashBaseUrlTrack, threads: Int = 2) =
        downloadBaseUrlStream(client, threads, url(track), root, track, emptyMap(),
            server.url("/manifest").toString(), controller) { _, _ -> }

    private fun serve(
        multiplier: Int = 1, slow: Boolean = false, validator: String? = etag,
        together: Boolean = false, replaceDuringRange: Boolean = false, modified: String? = null
    ) {
        val streams = mapOf("/${VIDEO.media}" to video.repeat(multiplier), "/${AUDIO.media}" to audio.repeat(multiplier))
        val arrived = CountDownLatch(if (together) 2 else 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val full = streams[path] ?: return MockResponse().setResponseCode(404)
                val response = MockResponse()
                validator?.let { response.setHeader("ETag", it) }
                modified?.let { response.setHeader("Last-Modified", it) }
                val range = request.getHeader("Range") ?: return response.setBody(full)
                val parts = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range)
                    ?: return response.setResponseCode(400)
                val start = parts.groupValues[1].toInt()
                val end = parts.groupValues[2].toInt()
                if (end >= full.length || start > end) return response.setResponseCode(416)
                if (range != "bytes=0-0") {
                    if (replaceDuringRange) response.setHeader("ETag", "\"version-2\"")
                    requested.add("$path:$start-$end")
                    if (slow) response.throttleBody(512, 25, TimeUnit.MILLISECONDS)
                    if (together && start < full.length / 2) {
                        arrived.countDown()
                        if (!arrived.await(5, TimeUnit.SECONDS)) return response.setResponseCode(408)
                    }
                }
                return response.setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${full.length}")
                    .setBody(full.substring(start, end + 1))
            }
        }
    }

    private fun oldLayout(
        validator: String? = etag, savedUrl: String = url(VIDEO), count: String = "3",
        total: Int = 16, oldMedia: Boolean = true, modified: String? = null
    ): Map<String, String> {
        val json = Gson().toJson(mapOf(
            "schemaVersion" to 1, "resourceUrl" to savedUrl, "totalLength" to total, "etag" to validator,
            "lastModified" to modified, "chunks" to listOf(
                mapOf("index" to 0, "start" to 0, "end" to 7),
                mapOf("index" to 1, "start" to 8, "end" to total - 1)
            )
        ))
        val old = mutableMapOf(
            "range_layout_v1.json" to json, "chunk_0" to count, "chunk_1" to "2"
        )
        if (oldMedia) old[VIDEO.media] = "012-----89------"
        for ((name, content) in old) root.resolve(name).writeText(content, Charsets.UTF_8)
        return old
    }

    private fun checkOldFiles(before: Map<String, String>) {
        before.forEach { (name, text) -> assertEquals(text, root.resolve(name).readText(Charsets.UTF_8)) }
    }

    @Test fun simultaneousTracksImportOnlyTheMatchingLegacyPrefixesAndKeepTheOriginals() = runBlocking {
        val before = oldLayout()
        serve(together = true)
        val results = withTimeout(15_000) {
            tracks.map { async(Dispatchers.IO) { fetch(it) } }.awaitAll()
        }
        assertEquals(setOf(
            "/${VIDEO.media}:3-7", "/${VIDEO.media}:10-15", "/${AUDIO.media}:0-7", "/${AUDIO.media}:8-15"
        ), requested.toSet())
        assertEquals(4, requested.size)
        tracks.zip(results).forEach { (track, media) ->
            assertEquals(root.resolve(track.directory).resolve(track.media), media)
            assertArrayEquals((if (track == VIDEO) video else audio).toByteArray(Charsets.UTF_8), media.readBytes())
            val dir = requireNotNull(media.parentFile)
            assertTrue(dir.resolve("range_layout_v1.json").readText(Charsets.UTF_8).contains(url(track)))
            for (i in 0..1) assertEquals("8", dir.resolve("chunk_$i").readText(Charsets.UTF_8))
        }
        checkOldFiles(before)
    }

    @Test fun pauseAndResumeTwoTracksWithFewerThreadsUsesEachTracksOwnOffsets() = runBlocking {
        val multiplier = 8192
        val half = video.length * multiplier / 2
        serve(multiplier, slow = true)
        fun count(track: DashBaseUrlTrack, index: Int) =
            root.resolve(track.directory).resolve("chunk_$index").takeIf { it.isFile }
                ?.readText(Charsets.UTF_8)?.toLongOrNull() ?: 0L
        withTimeout(20_000) {
            supervisorScope {
                val jobs = tracks.map { async(Dispatchers.IO) { fetch(it) } }
                while (tracks.any { count(it, 0) < 512 || count(it, 1) < 512 }) delay(10)
                controller.requestPause()
                jobs.joinAll()
                assertTrue(jobs.all { it.isCancelled })
            }
            assertTrue(controller.isPauseRequested())
            assertFalse(root.resolve("range_layout_v1.json").exists())
            val expected = tracks.flatMap { track -> (0..1).map { index ->
                val offset = count(track, index)
                assertTrue(offset in 1L until half.toLong())
                "/${track.media}:${index * half + offset}-${(index + 1) * half - 1}"
            } }
            controller.start()
            requested.clear()
            serve(multiplier)
            val resumed = tracks.map { async(Dispatchers.IO) { fetch(it, threads = 1) } }.awaitAll()
            assertEquals(expected.sorted(), requested.sorted())
            assertEquals(video.repeat(multiplier), resumed[0].readText(Charsets.UTF_8))
            assertEquals(audio.repeat(multiplier), resumed[1].readText(Charsets.UTF_8))
        }
    }

    private fun assertRestarts(before: Map<String, String>, validator: String? = etag) = runBlocking {
        serve(validator = validator)
        val actual = withTimeout(10_000) { fetch(VIDEO) }
        assertEquals(video, actual.readText(Charsets.UTF_8))
        assertEquals(listOf("/${VIDEO.media}:0-7", "/${VIDEO.media}:8-15"), requested.sorted())
        checkOldFiles(before)
    }

    private fun withOldFile(files: Map<String, String>, name: String, value: String): Map<String, String> {
        root.resolve(name).writeText(value, Charsets.UTF_8)
        return files + (name to value)
    }

    @Test fun sharedMarkersCannotProveWhichOfTwoExistingFilesWasWritten() {
        val mixed = withOldFile(oldLayout(), AUDIO.media, "wrong-audio-data")
        // This value could have been written by the second track which finished first.
        assertRestarts(withOldFile(mixed, "chunk_0", "8"))
    }

    @Test fun missingStartIsNotInterpretedAsZero() {
        val files = oldLayout()
        val name = "range_layout_v1.json"
        val malformed = files.getValue(name).replace("\"start\":0,", "")
        assertFalse(malformed == files.getValue(name))
        assertRestarts(withOldFile(files, name, malformed))
    }

    @Test fun duplicateChunkMarkerNumberIsAmbiguous() {
        assertRestarts(withOldFile(oldLayout(), "chunk_00", "8"))
    }

    @Test fun weakAndMalformedEntityTagsAreNotStrongValidators() {
        assertFalse(DashRangeResume.hasValidator("\"one\", \"two\"", null))
        assertFalse(DashRangeResume.hasValidator("\"invalid tag\"", null))
        assertFalse(DashRangeResume.hasValidator("W/\"weak\"", "Wed, 21 Oct 2015 07:28:00 GMT"))
        assertTrue(DashRangeResume.hasValidator("\"opaque,tag-1\"", null))
    }

    @Test fun changedUrlEvenWithSameTagRestarts() = assertRestarts(oldLayout(savedUrl = url(AUDIO)))
    @Test fun differentLengthRestarts() = assertRestarts(oldLayout(total = 17))
    @Test fun changedTagRestarts() = assertRestarts(oldLayout(validator = "\"version-0\""))
    @Test fun missingValidatorsRestart() = assertRestarts(oldLayout(validator = null), validator = null)
    @Test fun weakValidatorsRestart() = assertRestarts(oldLayout(validator = "W/$etag"), validator = "W/$etag")
    @Test fun invalidOffsetRestarts() = assertRestarts(oldLayout(count = "19"))
    @Test fun missingMediaRestarts() = assertRestarts(oldLayout(oldMedia = false))

    @Test fun changedValidatorAfterRangeProbeFailsWithoutPublishingMixedContent() {
        val before = oldLayout()
        serve(replaceDuringRange = true)
        val error = assertThrows(IOException::class.java) {
            runBlocking { withTimeout(10_000) { fetch(VIDEO) } }
        }
        assertTrue(error.message.orEmpty().contains("validator changed"))
        checkOldFiles(before)
    }

    @Test fun modificationDateOnlyReusesMatchingPrefixesAndSendsIfRange() = runBlocking {
        val date = "Wed, 21 Oct 2015 07:28:00 GMT"
        val previous = oldLayout(validator = null, modified = date)
        serve(validator = null, modified = date)
        assertEquals(video, withTimeout(10_000) { fetch(VIDEO) }.readText(Charsets.UTF_8))
        assertEquals(listOf("/${VIDEO.media}:10-15", "/${VIDEO.media}:3-7"), requested.sorted())
        assertEquals(4, server.requestCount)
        repeat(4) {
            val request = server.takeRequest()
            if (request.getHeader("Range") != null) assertEquals(date, request.getHeader("If-Range"))
        }
        checkOldFiles(previous)
    }

    @Test fun truncatedFileRejectsEvenAnInRangeMarker() {
        assertRestarts(withOldFile(oldLayout(), VIDEO.media, "012345678"))
    }

    @Test fun interruptedLayoutCommitIsNeverReused() {
        assertRestarts(withOldFile(oldLayout(), "range_layout_v1.json.tmp", "{}"))
    }

    @Test fun previousLayoutWithNullChunkIsInvalid() {
        val previous = oldLayout()
        val key = "range_layout_v1.json"
        val broken = previous.getValue(key).replace("\"chunks\":[", "\"chunks\":[null,")
        assertRestarts(withOldFile(previous, key, broken))
    }

    @Test fun aValidModificationDateCanIdentifyAnOlderResource() {
        assertTrue(DashRangeResume.hasValidator(null, "Wed, 21 Oct 2015 07:28:00 GMT"))
        assertFalse(DashRangeResume.hasValidator(null, "unknown"))
        assertFalse(DashRangeResume.hasValidator(null, "Wed, 21 Oct 2015 07:28:00 GMT suffix"))
    }
}
