package com.myAllVideoBrowser.ui.main.player

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.repository.PlaybackPositionStore
import com.myAllVideoBrowser.data.repository.VideoRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlayerSessionTest {
    private val input get() = PlaybackInput(
        Uri.parse("https://media.test/old.m3u8?key=private"),
        headers = mapOf("Authorization" to "media-only", "User-Agent" to "agent"),
        kind = PlaybackMediaKind.HLS, formatId = "selected", height = 720,
        source = VideoPlayerFragment.SOURCE_BROWSER, pageUrl = "https://page.test/watch",
        entryUrl = "https://entry.test/start.m3u8",
        entryHeaders = mapOf("Authorization" to "entry-only"),
        identity = "original", superX = true
    )

    @Test
    fun argumentCodecKeepsTheEntryAndMediaSeparateWithoutLoggingEither() {
        val args = Bundle().apply {
            putString(VideoPlayerFragment.VIDEO_URL, input.url.toString())
            putString(VideoPlayerFragment.VIDEO_HEADERS, """{"Authorization":"media-only"}""")
            putString(VideoPlayerFragment.VIDEO_MANIFEST_ENTRY_HEADERS, """{"Authorization":"entry-only"}""")
            putString(VideoPlayerFragment.VIDEO_MANIFEST_ENTRY_URL, input.entryUrl)
            putString(VideoPlayerFragment.VIDEO_MEDIA_KIND, "hls")
            putBoolean(VideoPlayerFragment.VIDEO_IS_LIVE, true)
        }
        val decoded = PlaybackInput.read(args, Uri.EMPTY, emptyMap())
        assertTrue(decoded.live)
        assertEquals(input.url, decoded.url)
        assertEquals(input.kind, decoded.kind)
        assertEquals(input.entryUrl, decoded.entryUrl)
        assertEquals("media-only", decoded.headers["Authorization"])
        assertEquals("entry-only", decoded.entryHeaders["Authorization"])
        assertFalse(decoded.toString().contains("private"))
        assertFalse(decoded.toString().contains("only"))
    }

    @Test
    fun anExplicitNewAddressCannotInheritOldMediaHeaders() {
        val args = Bundle().apply { putString(VideoPlayerFragment.VIDEO_URL, "https://other.test/media") }
        assertTrue(PlaybackInput.read(args, input.url, input.headers).headers.isEmpty())
        assertEquals(input.headers, PlaybackInput.read(null, input.url, input.headers).headers)
        args.putString(VideoPlayerFragment.VIDEO_HEADERS, "broken")
        assertTrue(PlaybackInput.read(args, input.url, input.headers).headers.isEmpty())
    }

    @Test
    fun authorizationRefreshUsesEntryAndOnlyOneAttemptPerSession() = runBlocking {
        val repository = RecordingRepository()
        val refresh = PlayerUrlRefresh(repository, { null }, Dispatchers.Unconfined)
        assertFalse(refresh.claim(input, 500))
        assertFalse(refresh.claim(input.copy(source = VideoPlayerFragment.SOURCE_VIDEO_LIBRARY), 401))
        assertTrue(refresh.claim(input, 403))
        assertFalse(refresh.claim(input, 401))
        val result = requireNotNull(refresh.refresh(input))
        assertEquals(input.entryUrl, repository.request?.url.toString())
        assertEquals("entry-only", repository.request?.header("Authorization"))
        assertEquals(1, repository.superXCalls)
        assertEquals(0, repository.regularCalls)
        assertEquals("https://media.test/new.m3u8", result.url.toString())
        assertEquals("original", result.identity)
        assertEquals("selected", result.formatId)
        assertFalse(result.headers.containsValue("entry-only"))
    }

    @Test
    fun extractorRefreshUsesExtractionInputAndItsOwnCookie() = runBlocking {
        val repository = RecordingRepository()
        val refresh = PlayerUrlRefresh(repository, { if (it.contains("extract.test")) "fresh" else null },
            Dispatchers.Unconfined)
        val selected = input.copy(superX = false, extractorInput = "https://extract.test/item")
        assertTrue(refresh.claim(selected, 401))
        requireNotNull(refresh.refresh(selected))
        assertEquals("https://extract.test/item", repository.request?.url.toString())
        assertNull(repository.request?.header("Authorization"))
        assertEquals("fresh", repository.request?.header("Cookie"))
        assertEquals("agent", repository.request?.header("User-Agent"))
        assertEquals(0, repository.superXCalls)
        assertEquals(1, repository.regularCalls)
    }

    @Test
    fun cancellationPropagatesAndMissingTargetsDoNotFetch() {
        val repository = RecordingRepository()
        val refresh = PlayerUrlRefresh(repository, { throw CancellationException() }, Dispatchers.Unconfined)
        assertThrows(CancellationException::class.java) { runBlocking { refresh.refresh(input) } }
        val invalid = input.copy(url = Uri.EMPTY, entryUrl = "")
        assertNull(runBlocking { refresh.refresh(invalid) })
        assertEquals(0, repository.superXCalls)
    }

    @Test
    fun onlyLatestForegroundTimeoutWinsAndAFirstFrameCancelsIt() {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.playbackState).thenReturn(Player.STATE_READY)
        Mockito.`when`(player.currentPosition).thenReturn(12_000L)
        Mockito.`when`(player.playWhenReady).thenReturn(true)
        val state = PlayerPresentation()
        assertTrue(state.stop(player))
        assertFalse(state.stop(player))
        val first = requireNotNull(state.start())
        state.firstFrame()
        assertNull(state.claimTimeout(first))
        state.stop(player)
        val second = requireNotNull(state.start())
        state.stop(player)
        val last = requireNotNull(state.start())
        assertNull(state.claimTimeout(second))
        val saved = requireNotNull(state.claimTimeout(last))
        assertEquals(12_000L, saved.positionMs)
        assertTrue(saved.shouldResumePlayback)
        assertNull(state.claimTimeout(last))
        state.close(player)
        assertFalse(state.stop(player))
    }

    @Test
    fun pipCallbacksDoNotSurviveExitOrClose() {
        val player = Mockito.mock(Player::class.java)
        val state = PlayerPresentation()
        var updates = 0
        state.setPip(player, true) { updates++ }
        state.setPip(player, true) { updates++ }
        val listener = org.mockito.ArgumentCaptor.forClass(Player.Listener::class.java)
        Mockito.verify(player).addListener(listener.capture())
        listener.value.onIsPlayingChanged(true)
        state.setPip(player, false) {}
        listener.value.onIsPlayingChanged(false)
        Mockito.verify(player).removeListener(listener.value)
        state.setPip(player, true) { updates++ }
        listener.value.onIsPlayingChanged(false)
        state.close(player)
        assertFalse(state.inPip)
        assertEquals(1, updates)
    }

    @Test
    fun localPositionIsMigratedOnceAndEmptyTimelineDoesNotEraseIt() {
        val store = PlaybackPositionStore(RuntimeEnvironment.getApplication())
        val local = input.copy(
            source = VideoPlayerFragment.SOURCE_VIDEO_LIBRARY,
            url = Uri.parse("file:///downloads/clip.mp4"), identity = "clip"
        )
        val key = PlaybackPositionKey.legacyLocalKey(local.url.toString())
        store.save(key, 17_000, 80_000)
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.currentTimeline).thenReturn(Timeline.EMPTY)
        val positions = PlaybackPositionSession(player, store, local)
        assertEquals(17_000L, positions.initialPlaybackPositionMs)
        assertNull(store.get(key))
        positions.persist(force = true, reason = PlaybackSaveReason.HOST_STOPPED)
        assertEquals(17_000L, store.get("local-download:clip")?.positionMs)
        positions.beforeReprepare(23_000)
        assertEquals(23_000L, positions.initialPlaybackPositionMs)
        assertNull(PlaybackPositionSession(player, store, local.copy(live = true)).initialPlaybackPositionMs)
    }

    private class RecordingRepository : VideoRepository {
        var superXCalls = 0
        var regularCalls = 0
        var request: Request? = null
        private fun result() = VideoInfo(formats = VideFormatEntityList(listOf(
            VideoFormatEntity(url = "https://media.test/other.m3u8", formatId = "other", height = 1080),
            VideoFormatEntity(url = "https://media.test/new.m3u8", formatId = "selected", height = 720)
        )))

        override fun refreshVideoInfoBySuperXDetector(
            url: Request, isM3u8: Boolean, isMpd: Boolean, isAudioCheck: Boolean
        ): VideoInfo {
            check(isM3u8 && !isMpd && !isAudioCheck)
            request = url
            superXCalls++
            return result()
        }

        override fun getVideoInfo(url: Request, isM3u8OrMpd: Boolean, isAudioCheck: Boolean): VideoInfo {
            request = url
            regularCalls++
            return result()
        }

        override fun getVideoInfoBySuperXDetector(
            url: Request, isM3u8: Boolean, isMpd: Boolean, isAudioCheck: Boolean
        ): VideoInfo = error("A refresh cannot reuse a cached result")

        override fun saveVideoInfo(videoInfo: VideoInfo) = error("No persistence expected")
    }
}
