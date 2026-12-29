package com.myAllVideoBrowser.util.media

import com.myAllVideoBrowser.data.local.room.entity.DownloadRequestData
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import org.junit.Assert.*
import org.junit.Test

class MediaSelectionTest {
    private val page = "https://page.example/view"
    private val media = "https://cdn.example/media"
    private val direct = VideoFormatEntity(
        formatId = "mp4", url = media, downloadStrategy = DownloadStrategy.DIRECT_HTTP.name
    )
    private fun candidate(vararg formats: VideoFormatEntity) = VideoInfo(
        originalUrl = page, isDetectedBySuperX = true,
        formats = VideFormatEntityList(formats.toList())
    )

    @Test fun frozenSelectionSurvivesCandidateAndConsumerMutation() {
        val headers = linkedMapOf("Authorization" to "first")
        val original = direct.copy(httpHeaders = headers)
        val video = candidate(original)
        val selection = requireNotNull(MediaSelection.fromCandidate(video, FormatIdentity.legacySelectionKey(original)))
        val before = original.id
        original.id = "changed"
        headers.clear()
        selection.format().id = "also changed"
        assertEquals(before, selection.format().id)
        assertEquals("first", selection.headers().mediaHeaders["Authorization"])
        assertThrows(UnsupportedOperationException::class.java) {
            (selection.format().httpHeaders as MutableMap).clear()
        }
        assertFalse(selection.isSuperX)
    }

    @Test fun invalidOrExpiredSelectionCannotDownloadANeighbourOrAnHtmlPage() {
        val invalid = direct.copy(formatId = "bad", downloadStrategy = DownloadStrategy.PAGE_EXTRACTOR.name)
        assertNull(MediaSelection.fromCandidate(candidate(direct, invalid), "bad"))
        assertNull(MediaSelection.fromCandidate(candidate(direct), "vanished"))
        assertNull(MediaSelection.fromCandidate(candidate(direct.copy(url = null, manifestUrl = page)), "mp4"))
    }

    @Test fun queueUsesSelectedCredentialsOnlyAndDoesNotPersistAnotherBody() {
        val request = DownloadRequestData(media, headers = mapOf("Cookie" to "session"), body = "body")
        val video = candidate(direct).copy(downloadUrls = listOf(request, DownloadRequestData("https://other.example/")))
        val selected = requireNotNull(MediaSelection.fromCandidate(video, "mp4", forQueue = true))
        val queued = selected.queueSnapshot(video, "id", "title")
        assertTrue(queued.isRegularDownload)
        assertFalse(queued.isDetectedBySuperX)
        assertEquals("session", queued.formats.formats.single().httpHeaders?.get("Cookie"))
        assertNull(queued.downloadUrls.single().body)
        assertNull(queued.downloadUrls.single().headers["Cookie"])
    }

    @Test fun telegramQueuePolicyRunsBeforeTheStrategyIsFrozen() {
        val video = candidate(direct).copy(originalUrl = "https://t.me/channelname/123")
        val selection = requireNotNull(MediaSelection.fromCandidate(video, "mp4", forQueue = true))
        assertEquals(DownloadStrategy.YTDLP_FORMAT, selection.strategy)
        assertEquals(video.originalUrl, selection.extractorInputUrl)
        assertNull(selection.mediaUrl)
        assertNull(selection.format().httpHeaders)
    }

    @Test fun missingEntryGroupFiltersCredentialsBySchemeHostAndPort() {
        for (entry in listOf("https://different.example/m", "http://cdn.example/m", "https://cdn.example:8443/m")) {
            val selection = MediaSelection.resolve(candidate(direct), direct.copy(
                downloadStrategy = DownloadStrategy.DASH_MANIFEST.name, sourcePageUrl = page,
                manifestRequestUrl = entry, httpHeaders = mapOf("Cookie" to "scoped", "Authorization" to "private")
            ))
            val groups = selection.headers()
            assertEquals("scoped", groups.mediaHeaders["Cookie"])
            assertEquals(mapOf("Origin" to "https://page.example"), groups.manifestEntryHeaders)
        }
    }

    @Test fun unscopedExtractorHeadersCannotCarryCredentials() {
        val raw = mapOf("CoOkie" to "a", " Authorization " to "b", "Proxy-Authorization" to "c", "User-Agent" to "ua")
        assertEquals(mapOf("User-Agent" to "ua"), MediaRequestHeaderPolicy.forTarget(raw, "", media))
    }
}
