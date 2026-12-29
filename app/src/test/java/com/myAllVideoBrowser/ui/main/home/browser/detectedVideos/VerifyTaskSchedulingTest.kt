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
import io.reactivex.rxjava3.schedulers.TestScheduler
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
class VerifyTaskSchedulingTest {
    private lateinit var viewModel: VideoDetectionTabViewModel
    private lateinit var repository: ScriptedRepository
    private lateinit var mainScheduler: TestScheduler
    private lateinit var videoScheduler: TestScheduler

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
        mainScheduler = TestScheduler()
        videoScheduler = TestScheduler()
        val schedulers = object : BaseSchedulers {
            override val computation: Scheduler = Schedulers.trampoline()
            override val io: Scheduler = Schedulers.trampoline()
            override val newThread: Scheduler = Schedulers.trampoline()
            override val single: Scheduler = Schedulers.trampoline()
            override val mainThread: Scheduler = mainScheduler
            override val videoService: Scheduler = videoScheduler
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
        viewModel.start()
    }

    private fun baseRequest(headers: Map<String, String>): Request =
        Request.Builder().url(mediaUrl).headers(headers.toHeaders()).build()

    private fun hlsInfo(request: Request, title: String): VideoInfo {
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
            title = title,
            originalUrl = request.url.toString(),
            formats = VideFormatEntityList(listOf(format)),
            duration = 1_290_000L,
            isDetectedBySuperX = true
        ).apply { ext = "mp4" }
    }

    @Test
    fun oldPageEventCapturedBeforeSwitch_isRejectedAtStart() {
        val oldGeneration = viewModel.currentPageGeneration()
        viewModel.beginPageContext("https://new.example/page")
        val request = baseRequest(
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl,
                "Origin" to "https://hsex.men"
            )
        )

        viewModel.startVerifyProcess(
            request,
            true,
            false,
            null,
            pageGeneration = oldGeneration
        )
        videoScheduler.triggerActions()
        mainScheduler.triggerActions()

        assertTrue(repository.requests.isEmpty())
        assertTrue(viewModel.detectedVideosList.get().orEmpty().isEmpty())
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().isEmpty())
        assertFalse(viewModel.downloadButtonState.get() is DownloadButtonStateCanDownload)
    }

    @Test
    fun resultQueuedToMain_isDroppedWhenPageSwitchesBeforeDelivery() {
        val generation = viewModel.currentPageGeneration()
        repository.responder = { request, _ -> hlsInfo(request, "old-page") }
        val request = baseRequest(
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl
            )
        )

        viewModel.startVerifyProcess(request, true, false, null, generation)
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().contains(mediaUrl))
        videoScheduler.triggerActions()
        assertEquals(1, repository.requests.size)
        // 结果已在主线程队列中等待消费，此时切换页面。
        viewModel.beginPageContext("https://new.example/page")
        assertTrue(viewModel.detectedVideosList.get().orEmpty().isEmpty())

        mainScheduler.triggerActions()

        assertTrue(viewModel.detectedVideosList.get().orEmpty().isEmpty())
        assertTrue(viewModel.sortedDetectedVideosList.get().orEmpty().isEmpty())
        assertFalse(viewModel.downloadButtonState.get() is DownloadButtonStateCanDownload)
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().isEmpty())
        assertFalse(viewModel.hasCheckLoadingsM3u8().get())
    }

    @Test
    fun sameUrlNewGenerationTakeover_syncOldDoFinallyDoesNotAffectNewOwnershipLoadingOrResult() {
        val oldGeneration = viewModel.currentPageGeneration()
        val oldRequest = baseRequest(
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl
            )
        )
        val newPageUrl = "https://hsex.men/video-1268900.htm?reloaded=1"
        val newRequest = baseRequest(
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to newPageUrl,
                "Origin" to "https://hsex.men"
            )
        )
        repository.responder = { request, index ->
            if (index == 0) hlsInfo(request, "old-page") else hlsInfo(request, "new-page")
        }

        viewModel.startVerifyProcess(oldRequest, true, false, null, oldGeneration)
        videoScheduler.triggerActions()
        assertEquals(1, repository.requests.size)
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().contains(mediaUrl))
        // 旧任务结果已进入主线程队列但尚未发布。
        assertTrue(viewModel.detectedVideosList.get().orEmpty().isEmpty())

        val newGeneration = viewModel.beginPageContext(newPageUrl)
        viewModel.startVerifyProcess(newRequest, true, false, null, newGeneration)

        // 新任务已注册并标记加载；同步取消旧任务会触发旧 doFinally，但不得清理新状态。
        assertEquals(1, repository.requests.size)
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().contains(mediaUrl))
        assertTrue(viewModel.hasCheckLoadingsM3u8().get())

        // 主线程队列里旧结果即使被调度也不能发布，新任务 loading 仍在。
        mainScheduler.triggerActions()
        assertTrue(viewModel.detectedVideosList.get().orEmpty().isEmpty())
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().contains(mediaUrl))
        assertTrue(viewModel.hasCheckLoadingsM3u8().get())

        videoScheduler.triggerActions()
        assertEquals(2, repository.requests.size)
        mainScheduler.triggerActions()

        val videos = viewModel.detectedVideosList.get().orEmpty()
        assertEquals(1, videos.size)
        assertEquals("new-page", videos.first().title)
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().isEmpty())
        assertFalse(viewModel.hasCheckLoadingsM3u8().get())
    }

    @Test
    fun newPageDetectionWhileOldTaskStillInFlight_isNotBlockedByOldOwner() {
        val oldGeneration = viewModel.currentPageGeneration()
        val oldRequest = baseRequest(
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to pageUrl
            )
        )
        val newPageUrl = "https://hsex.men/video-1268900.htm?page=2"
        val newRequest = baseRequest(
            mapOf(
                "User-Agent" to "SurfSave",
                "Referer" to newPageUrl,
                "Origin" to "https://hsex.men"
            )
        )
        repository.responder = { request, _ ->
            val title = if (request.headers["Referer"] == newPageUrl) "new-page" else "old-page"
            hlsInfo(request, title)
        }

        viewModel.startVerifyProcess(oldRequest, true, false, null, oldGeneration)
        assertEquals(0, repository.requests.size)
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().contains(mediaUrl))

        val newGeneration = viewModel.beginPageContext(newPageUrl)
        viewModel.startVerifyProcess(newRequest, true, false, null, newGeneration)
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().contains(mediaUrl))

        videoScheduler.triggerActions()
        mainScheduler.triggerActions()

        assertEquals(1, repository.requests.size)
        assertEquals(newPageUrl, repository.requests.single().headers["Referer"])
        val videos = viewModel.detectedVideosList.get().orEmpty()
        assertEquals(1, videos.size)
        assertEquals("new-page", videos.first().title)
        assertTrue(viewModel.m3u8LoadingList.get().orEmpty().isEmpty())
    }

    @Test
    fun cancellingPendingUpgradeAllowsAnImmediateSameGenerationRetry() {
        repository.responder = { request, index -> hlsInfo(request, "run-$index") }
        val request = baseRequest(mapOf("Referer" to pageUrl))
        val stronger = baseRequest(mapOf("Referer" to pageUrl, "Origin" to "https://hsex.men"))
        viewModel.startVerifyProcess(request, true, false)
        repeat(10) { viewModel.startVerifyProcess(stronger, true, false) }
        videoScheduler.triggerActions()
        viewModel.cancelAllCheckJobs()
        viewModel.startVerifyProcess(stronger, true, false)
        mainScheduler.triggerActions()
        assertTrue(viewModel.detectedVideosList.get().orEmpty().isEmpty())
        assertTrue(viewModel.hasCheckLoadingsM3u8().get())
        videoScheduler.triggerActions()
        mainScheduler.triggerActions()
        assertEquals(2, repository.requests.size)
        assertEquals("run-1", viewModel.detectedVideosList.get().orEmpty().single().title)
        assertFalse(viewModel.hasCheckLoadingsM3u8().get())
    }

    @Test
    fun manualLoadingAndVerificationWithTheSameKeyRemainIndependent() {
        val request = baseRequest(mapOf("Referer" to pageUrl))
        viewModel.updateM3u8Loading(mediaUrl, true)
        viewModel.startVerifyProcess(request, true, false)
        viewModel.updateM3u8Loading(mediaUrl, false)
        assertTrue(viewModel.hasCheckLoadingsM3u8().get())
        viewModel.updateM3u8Loading(mediaUrl, true)
        videoScheduler.triggerActions()
        mainScheduler.triggerActions()
        assertTrue(viewModel.hasCheckLoadingsM3u8().get())
        viewModel.updateM3u8Loading(mediaUrl, false)
        assertFalse(viewModel.hasCheckLoadingsM3u8().get())
    }

    private class ScriptedRepository : VideoRepository {
        val requests = mutableListOf<Request>()
        var responder: (Request, Int) -> VideoInfo? = { _, _ -> null }

        override fun getVideoInfoBySuperXDetector(
            url: Request,
            isM3u8: Boolean,
            isMpd: Boolean,
            isAudioCheck: Boolean
        ): VideoInfo? {
            val index = requests.size
            requests += url
            return responder(url, index)
        }

        override fun getVideoInfo(
            url: Request,
            isM3u8OrMpd: Boolean,
            isAudioCheck: Boolean
        ): VideoInfo? = null

        override fun saveVideoInfo(videoInfo: VideoInfo) = Unit
    }
}
