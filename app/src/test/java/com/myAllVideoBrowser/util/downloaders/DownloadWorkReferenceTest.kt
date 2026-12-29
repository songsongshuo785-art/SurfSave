package com.myAllVideoBrowser.util.downloaders

import android.app.Application
import androidx.work.Data
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.RoomConverter
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.Constants
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.DownloaderActions
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.media.DownloadStrategy
import com.myAllVideoBrowser.util.media.MediaSelection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadWorkReferenceTest {
    private val id = "download-id"
    private val token = "current"
    private val entry = "https://entry.example/start"
    private val media = "https://media.example/content"
    private val page = "https://page.example/view"
    private val extractor = "https://page.example/extractor"
    private val input = DownloadWorkReference.create(id, token)
        .putString(Constants.ACTION_KEY, DownloaderActions.DOWNLOAD).build()

    private fun task(strategy: DownloadStrategy = DownloadStrategy.DIRECT_HTTP): ProgressInfo {
        val format = VideoFormatEntity(
            formatId = "chosen", url = media, downloadStrategy = strategy.name,
            extractorInputUrl = extractor, sourcePageUrl = page, manifestRequestUrl = entry,
            httpHeaders = mapOf("Cookie" to "raw=xyz", "Authorization" to "auth"),
            manifestRequestHeaders = mapOf("Cookie" to "entry-only")
        )
        val video = VideoInfo(
            title = "original", ext = "mp4", duration = 340, isLive = true,
            originalUrl = page, isDetectedBySuperX = true,
            formats = VideFormatEntityList(listOf(format.copy(formatId = "other"), format))
        )
        val chosen = requireNotNull(MediaSelection.fromCandidate(video, "chosen", forQueue = true))
        val snapshot = chosen.queueSnapshot(video, id, "saved")
        val json = RoomConverter().convertListVideosToJson(snapshot)
        return ProgressInfo(
            id = id, videoInfo = RoomConverter().convertJsonToVideo(json),
            executionToken = token, downloadStatus = VideoTaskState.PREPARE
        )
    }

    @Test fun processRestartRebuildsEveryEngineFromRoomOnly() {
        assertEquals(setOf("DOWNLOAD_INPUT_VERSION", Constants.TASK_ID_KEY, Constants.EXECUTION_TOKEN_KEY,
            Constants.ACTION_KEY), input.keyValueMap.keys)
        for (strategy in DownloadStrategy.entries) {
            val current = task(strategy)
            assertEquals("chosen", current.videoInfo.formats.formats.single().formatId)
            val engine = DownloadEngineKindResolver.kindOf(current)
            val restored = requireNotNull(DownloadWorkReference.restore(input, current, engine))
            assertEquals(strategy, restored.selection?.strategy)
            assertEquals("saved.mp4", restored.fileName)
            assertEquals(340L, restored.duration)
            assertTrue(restored.live)
            when (engine) {
                DownloadEngineKind.REGULAR -> {
                    assertEquals(media, restored.url)
                    assertEquals("raw=xyz", restored.headers["Cookie"])
                    assertEquals("auth", restored.headers["Authorization"])
                }
                DownloadEngineKind.SUPERX -> {
                    assertEquals(entry, restored.url)
                    assertEquals("entry-only", restored.headers["Cookie"])
                    assertNull(restored.headers["Authorization"])
                }
                DownloadEngineKind.YTDLP -> {
                    assertEquals(extractor, restored.url)
                    assertTrue(restored.headers.isEmpty())
                }
            }
        }
    }

    @Test fun missingReassignedPausedOrWrongEngineCannotRun() {
        val row = task()
        val engine = DownloadEngineKind.REGULAR
        assertNull(DownloadWorkReference.restore(input, row, DownloadEngineKind.SUPERX))
        for (other in listOf(null, row.copy(id = "other"), row.copy(executionToken = "replaced"),
            row.copy(downloadStatus = VideoTaskState.PAUSE), row.copy(downloadStatus = VideoTaskState.SUCCESS))) {
            assertNull(DownloadWorkReference.restore(input, other, engine))
        }
    }

    @Test fun cancellationCanCleanItsOwnFilesAfterRowRemoval() {
        val row = task()
        val cancel = DownloadWorkReference.control(row, DownloaderActions.CANCEL).build()
        val payload = requireNotNull(DownloadWorkReference.restore(cancel, null, DownloadEngineKind.REGULAR))
        assertEquals("saved.mp4", payload.fileName)
        assertNull(payload.selection)
        assertTrue(payload.headers.isEmpty())
        assertNull(DownloadWorkReference.restore(cancel, row.copy(executionToken = "new"), DownloadEngineKind.REGULAR))
        assertNull(DownloadWorkReference.restore(cancel, null, DownloadEngineKind.YTDLP))
    }

    @Test fun onlyUnversionedDataMayUsePreferences() {
        assertFalse(DownloadWorkReference.usesRoom(Data.Builder().putString(Constants.URL_KEY, media).build()))
        val invalid = Data.Builder().putInt("DOWNLOAD_INPUT_VERSION", 45).putString(Constants.URL_KEY, media).build()
        assertThrows(IllegalArgumentException::class.java) { DownloadWorkReference.usesRoom(invalid) }
    }

    @Test fun legacyPreferencesRoundTripAndTruncatedStreamIsRejected() {
        val legacy = GenericDownloader.getInstance()
        listOf("", "旧版请求", "x".repeat(9000)).forEach {
            assertEquals(it, legacy.decompressString(legacy.compressString(it)))
        }
        assertThrows(IllegalArgumentException::class.java) { legacy.decompressString("") }
    }

    @Test fun anUnstampedUnknownManifestIsNotGuessedToBeHls() {
        val old = VideoInfo(isDetectedBySuperX = true, formats = VideFormatEntityList(
            listOf(VideoFormatEntity(url = media))
        ))
        assertThrows(IllegalArgumentException::class.java) {
            DownloadWorkReference.resolve(old, DownloadEngineKind.SUPERX)
        }
    }
}
