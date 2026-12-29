package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import android.app.Application
import androidx.databinding.ObservableBoolean
import androidx.databinding.ObservableInt
import com.myAllVideoBrowser.data.local.model.Proxy
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.repository.VideoRepository
import com.myAllVideoBrowser.ui.main.home.browser.DownloadButtonStateCanDownload
import com.myAllVideoBrowser.ui.main.settings.SettingsViewModel
import com.myAllVideoBrowser.util.ContextUtils
import com.myAllVideoBrowser.util.media.DownloadStrategy
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import com.myAllVideoBrowser.util.scheduler.BaseSchedulers
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.schedulers.Schedulers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class VerifyTaskLifecycleTest {
    private lateinit var viewModel: VideoDetectionTabViewModel
    private lateinit var repository: ScriptedRepository

    private val pageUrl = "https://hsex.men/video-1268900.htm"
    private val mediaUrl = "https://cdn.hdcdn.store/1798520348/token/hls/1268900/index.m3u8"

    @Before
    fun setUp() {
        ContextUtils.initApplicationContext(RuntimeEnvironment.getApplication())
        val settings = Mockito.mock(SettingsViewModel::class.java)
        Mockito.`when`(settings.isUseLegacyM3u8Detection).thenReturn(ObservableBoolean(false))
        Mockito.`when`(settings.isCheckOnAudio).thenReturn(ObservableBoolean(false))
        Mockito.`when`(settings.isFilterShortVideos).thenReturn(ObservableBoolean(false))
        Mockito.`when`(settings.shortVideoFilterDurationSeconds).thenReturn(ObservableInt(40))
        Mockito.`when`(settings.videoDetectionThreshold).thenReturn(ObservableInt(4 * 1024 * 1024))

        repository = ScriptedRepository()
        val schedulers = object : BaseSchedulers {
            override val computation: Scheduler = Schedulers.trampoline()
            override val io: Scheduler = Schedulers.trampoline()
            override val newThread: Scheduler = Schedulers.trampoline()
            override val single: Scheduler = Schedulers.trampoline()
            override val mainThread: Scheduler = Schedulers.trampoline()
            override val videoService: Scheduler = Schedulers.trampoline()
        }
        val client = OkHttpClient()
        val proxyClient = OkHttpProxyClient(
            client,
            client,
            { Proxy.noProxy() },
            { "" to "" }
        )
        viewModel = VideoDetectionTabViewModel(repository, schedulers, proxyClient)
        viewModel.settingsModel = settings
        viewModel.beginPageContext(pageUrl)
    }

    private fun baseRequest(headers: Map<String, String>): Request =
        Request.Builder().url(mediaUrl).headers(headers.toHeaders()).build()

    private fun upgradedRequest(): Request = baseRequest(
        mapOf(
            "User-Agent" to "SurfSave",
            "Referer" to pageUrl,
            "Origin" to "https://hsex.men"
        )
    )

    private fun hlsInfo(request: Request): VideoInfo {
        val headers = request.headers.toMap()
        val format = VideoFormatEntity(
            formatId = "hls-media",
            format = "hls-480p",
            formatNote = "480p",
            downloadStrategy = DownloadStrategy.HLS_MANIFEST.name,
            ext = "mp4",
            vcodec = "unknown",
            acodec = "unknown",
            url = request.url.toString(),
            manifestUrl = request.url.toString(),
            protocol = "m3u8_native",
            httpHeaders = headers,
            manifestRequestUrl = request.url.toString(),
            manifestRequestHeaders = headers,
            sourcePageUrl = headers["Referer"],
            height = 480,
            width = 0,
            duration = 1_290_000L
        )
        return VideoInfo(
            title = "HLS Stream",
            originalUrl = request.url.toString(),
            formats = VideFormatEntityList(listOf(format)),
            duration = 1_290_000L,
            isDetectedBySuperX = true
        ).apply { ext = "mp4" }
    }

    @Test
    fun upgradedContextVerifiedLater_updatesFinalCandidate() {
        repository.onSuperX = { request, callIndex ->
            if (callIndex == 0) {
                viewModel.startVerifyProcess(upgradedRequest(), true, false, null)
            }
            hlsInfo(request)
        }
        val initial = baseRequest(
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl
            )
        )

        viewModel.startVerifyProcess(initial, true, false, null)

        assertEquals(2, repository.requests.size)
        assertEquals("https://hsex.men", repository.requests[1].headers["Origin"])
        val videos = viewModel.detectedVideosList.get().orEmpty()
        assertEquals(1, videos.size)
        val format = videos.first().formats.formats.single()
        assertEquals("https://hsex.men", format.httpHeaders?.get("Origin"))
        assertTrue(viewModel.downloadButtonState.get() is DownloadButtonStateCanDownload)
    }

    @Test
    fun resultFromPreviousPageGeneration_isDroppedAfterPageSwitch() {
        repository.onSuperX = { request, _ ->
            viewModel.beginPageContext("https://new.example/page")
            hlsInfo(request)
        }
        val initial = baseRequest(mapOf("User-Agent" to "SurfSave", "Referer" to pageUrl))

        viewModel.startVerifyProcess(initial, true, false, null)

        assertEquals(1, repository.requests.size)
        assertTrue(viewModel.detectedVideosList.get().orEmpty().isEmpty())
        assertTrue(viewModel.sortedDetectedVideosList.get().orEmpty().isEmpty())
        assertFalse(viewModel.downloadButtonState.get() is DownloadButtonStateCanDownload)
    }

    @Test
    fun multipleUpgradesWhileInFlight_keepBestPendingContextAndRerunOnce() {
        val withCookieRequest = baseRequest(
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl,
                "Origin" to "https://hsex.men",
                "Cookie" to "session=2"
            )
        )
        repository.onSuperX = { request, callIndex ->
            if (callIndex == 0) {
                val originOnly = baseRequest(
                    mapOf(
                        "User-Agent" to "SurfSave",
                        "Referer" to pageUrl,
                        "Origin" to "https://hsex.men"
                    )
                )
                viewModel.startVerifyProcess(originOnly, true, false, null)
                viewModel.startVerifyProcess(withCookieRequest, true, false, null)
            }
            hlsInfo(request)
        }
        val initial = baseRequest(mapOf("User-Agent" to "SurfSave", "Referer" to pageUrl))

        viewModel.startVerifyProcess(initial, true, false, null)

        assertEquals(2, repository.requests.size)
        val upgradedHeaders = repository.requests[1].headers
        assertEquals("https://hsex.men", upgradedHeaders["Origin"])
        assertEquals("session=2", upgradedHeaders["Cookie"])
        val videos = viewModel.detectedVideosList.get().orEmpty()
        assertEquals(1, videos.size)
        val finalHeaders = videos.first().formats.formats.single().httpHeaders.orEmpty()
        assertEquals("https://hsex.men", finalHeaders["Origin"])
        assertEquals("session=2", finalHeaders["Cookie"])
    }

    private class ScriptedRepository : VideoRepository {
        val requests = mutableListOf<Request>()
        var onSuperX: (Request, Int) -> VideoInfo? = { _, _ -> null }

        override fun getVideoInfoBySuperXDetector(
            url: Request,
            isM3u8: Boolean,
            isMpd: Boolean,
            isAudioCheck: Boolean
        ): VideoInfo? {
            val index = requests.size
            requests += url
            return onSuperX(url, index)
        }

        override fun getVideoInfo(
            url: Request,
            isM3u8OrMpd: Boolean,
            isAudioCheck: Boolean
        ): VideoInfo? = null

        override fun saveVideoInfo(videoInfo: VideoInfo) = Unit
    }
}
