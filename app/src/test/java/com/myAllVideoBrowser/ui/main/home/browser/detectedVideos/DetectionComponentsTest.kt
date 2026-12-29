package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.media.DownloadStrategy
import com.myAllVideoBrowser.util.media.FormatIdentity
import com.myAllVideoBrowser.util.media.MediaSelection
import org.junit.Assert.*
import org.junit.Test

class DetectionComponentsTest {
    private val page = "https://page.example/watch"
    private val direct = VideoFormatEntity(formatId = "file", url = "https://cdn.example/v.mp4")
    private val stream = VideoFormatEntity(
        formatId = "hls-720", url = "https://cdn.example/master.m3u8",
        downloadStrategy = DownloadStrategy.HLS_MANIFEST.name, height = 720
    )

    @Test fun startAndReloadRetainOnlyTheOriginalRestoredList() {
        val tab = DetectionPageSession()
        assertEquals(DetectionPageSession.Start.RESTORED, tab.start(page, page))
        assertEquals(DetectionPageSession.Start.DUPLICATE, tab.start(page, page))
        assertEquals(DetectionPageSession.Start.NEW, tab.start("$page/next", page))
        assertEquals(DetectionPageSession.Start.NEW, tab.start(page, page))
        tab.reload("$page/redirect")
        assertEquals(DetectionPageSession.Start.DUPLICATE, tab.start("$page/redirect", page))
    }

    @Test fun finishingOneRegularCheckNeverClearsASecondOrReclaimedOne() {
        val tab = DetectionPageSession()
        tab.begin(page)
        val old = tab.regular("url")
        val second = tab.regular("url")
        tab.finish(old)
        assertEquals(setOf("url"), tab.loadingUrls())
        tab.invalidateChecks()
        assertFalse(tab.accepts(second))
        val current = tab.regular("url")
        tab.finish(second)
        assertTrue(tab.accepts(current))
        assertEquals(setOf("url"), tab.loadingUrls())
        tab.begin(page)
        assertFalse(tab.accepts(current))
        assertTrue(tab.loadingUrls().isEmpty())
    }

    @Test fun pageMetadataProtectionAndProbesAreScopedToOneTabAndGeneration() {
        val session = DetectionPageSession()
        val old = session.begin(page)
        val metadata = PageMediaMetadata(pageUrl = page, durationMs = 5000)
        assertTrue(session.update(old, metadata))
        assertTrue(session.markProtected(old))
        assertTrue(session.imageProbes.tryAcquire(old, "image"))
        val current = session.begin(page)
        assertNotEquals(old, current)
        assertFalse(session.update(old, metadata))
        assertFalse(session.markProtected(old))
        assertTrue(session.imageProbes.tryAcquire(current, "image"))
        session.imageProbes.release(old, "image")
        assertFalse(session.imageProbes.tryAcquire(current, "image"))
        assertEquals(PageMediaMetadata(pageUrl = page), session.metadata)
        assertEquals(0L, DetectionPageSession().generation)
    }

    @Test fun mixedLegacyDirectAndManifestKeepIndependentStrategiesAndOrder() {
        val file = VideoInfo(originalUrl = page, isRegularDownload = true,
            formats = VideFormatEntityList(listOf(direct)))
        val hls = VideoInfo(originalUrl = page, isDetectedBySuperX = true,
            formats = VideFormatEntityList(listOf(stream)))
        for ((first, second) in listOf(file to hls, hls to file)) {
            val merged = DetectionCandidateMerger.merge(first, second)
            assertEquals(first.id, merged.id)
            assertEquals(first.formats.formats.first().formatId, merged.formats.formats.first().formatId)
            val directKey = FormatIdentity.of(file, direct)
            assertEquals(directKey, DetectionCandidateMerger.reselectKey(merged, directKey))
            assertEquals(DownloadStrategy.DIRECT_HTTP, MediaSelection.fromCandidate(merged, directKey)?.strategy)
            assertTrue(requireNotNull(MediaSelection.fromCandidate(merged, "hls-720")).isSuperX)
        }
        assertNull(direct.downloadStrategy)
    }

    @Test fun newResolutionDoesNotTakeOverAnExistingManualSelection() {
        val old = VideoInfo(originalUrl = page, formats = VideFormatEntityList(listOf(stream)))
        val newer = old.copy(formats = VideFormatEntityList(
            listOf(stream.copy(height = 1080, formatId = "hls-1080"), stream)
        ))
        val merged = DetectionCandidateMerger.merge(old, newer)
        assertEquals(2, merged.formats.formats.size)
        assertEquals(FormatIdentity.of(old, stream), DetectionCandidateMerger.reselectKey(merged, "hls-720"))
    }
}
