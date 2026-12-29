package com.myAllVideoBrowser.data.repository

import com.myAllVideoBrowser.data.local.model.Proxy
import com.myAllVideoBrowser.data.local.model.ProxyType
import com.myAllVideoBrowser.data.local.room.entity.DownloadRequestData
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VideoRepositoryContextCacheTest {

    private lateinit var remote: CountingRemoteRepository
    private lateinit var repository: VideoRepositoryImpl
    private var proxy = Proxy.noProxy()

    @Before
    fun setup() {
        remote = CountingRemoteRepository()
        repository = VideoRepositoryImpl(remote) { proxy }
    }

    @Test
    fun regularDetectorBypassesCacheBecauseAuthenticationIsImplicit() {
        val request = request(cookie = "session=one", referer = "https://page.example/one")

        val first = repository.getVideoInfo(request, false, false)
        val second = repository.getVideoInfo(request, false, false)

        assertNotSame(first, second)
        assertEquals(2, remote.regularCalls)
    }

    @Test
    fun identicalSuperXRequestReusesCacheWithoutSharingInstances() {
        val request = request(cookie = "session=one", referer = "https://page.example/one")

        val first = repository.getVideoInfoBySuperXDetector(request, true, false, false)
        val second = repository.getVideoInfoBySuperXDetector(request, true, false, false)

        assertNotSame(first, second)
        assertEquals(first?.id, second?.id)
        assertEquals(1, remote.superXCalls)
    }

    @Test
    fun cookieAndPageContextChangesDoNotReuseResult() {
        val first = repository.getVideoInfoBySuperXDetector(
            request(cookie = "session=one", referer = "https://page.example/one"),
            true,
            false,
            false
        )
        val second = repository.getVideoInfoBySuperXDetector(
            request(cookie = "session=two", referer = "https://page.example/one"),
            true,
            false,
            false
        )
        val third = repository.getVideoInfoBySuperXDetector(
            request(cookie = "session=two", referer = "https://page.example/two"),
            true,
            false,
            false
        )

        assertNotSame(first, second)
        assertNotSame(second, third)
        assertEquals(3, remote.superXCalls)
    }

    @Test
    fun detectorFlagsArePartOfCacheKey() {
        val request = request()

        repository.getVideoInfoBySuperXDetector(request, true, false, false)
        repository.getVideoInfoBySuperXDetector(request, false, true, false)
        repository.getVideoInfoBySuperXDetector(request, true, false, true)

        assertEquals(3, remote.superXCalls)
    }

    @Test
    fun proxyCredentialsAndTypeArePartOfCacheKey() {
        val request = request()
        proxy = proxy(password = "first", type = ProxyType.HTTP)
        val first = repository.getVideoInfoBySuperXDetector(request, true, false, false)

        proxy = proxy(password = "second", type = ProxyType.HTTP)
        val second = repository.getVideoInfoBySuperXDetector(request, true, false, false)

        proxy = proxy(password = "second", type = ProxyType.SOCKS5)
        val third = repository.getVideoInfoBySuperXDetector(request, true, false, false)

        assertNotSame(first, second)
        assertNotSame(second, third)
        assertEquals(3, remote.superXCalls)
    }

    @Test
    fun requestsWithBodiesBypassCache() {
        val request = Request.Builder()
            .url(MEDIA_URL)
            .post("request-body".toRequestBody())
            .build()

        val first = repository.getVideoInfoBySuperXDetector(request, true, false, false)
        val second = repository.getVideoInfoBySuperXDetector(request, true, false, false)

        assertNotSame(first, second)
        assertEquals(2, remote.superXCalls)
    }

    @Test
    fun headerNamesAndDistinctHeaderOrderAreCanonicalButSameNameValueOrderIsPreserved() {
        val firstRequest = Request.Builder()
            .url(MEDIA_URL)
            .addHeader("X-B", "two")
            .addHeader("X-Multi", "first")
            .addHeader("x-multi", "second")
            .addHeader("X-A", "one")
            .get()
            .build()
        val equivalentRequest = Request.Builder()
            .url(MEDIA_URL)
            .addHeader("x-a", "one")
            .addHeader("X-MULTI", "first")
            .addHeader("x-Multi", "second")
            .addHeader("x-b", "two")
            .get()
            .build()
        val reversedMultiValueRequest = Request.Builder()
            .url(MEDIA_URL)
            .addHeader("X-A", "one")
            .addHeader("X-Multi", "second")
            .addHeader("X-Multi", "first")
            .addHeader("X-B", "two")
            .get()
            .build()

        val first = repository.getVideoInfoBySuperXDetector(firstRequest, true, false, false)
        val equivalent = repository.getVideoInfoBySuperXDetector(
            equivalentRequest,
            true,
            false,
            false
        )
        val reversed = repository.getVideoInfoBySuperXDetector(
            reversedMultiValueRequest,
            true,
            false,
            false
        )

        assertEquals(first?.id, equivalent?.id)
        assertNotSame(first, equivalent)
        assertNotSame(equivalent, reversed)
        assertEquals(2, remote.superXCalls)
    }

    @Test
    fun cachedVideoInfoIsDeeplyIsolatedFromCallerMutation() {
        val request = request()
        val first = requireNotNull(
            repository.getVideoInfoBySuperXDetector(request, true, false, false)
        )
        first.title = "mutated-first"
        (first.downloadUrls.single().headers as MutableMap<String, String>)["Cookie"] =
            "mutated-first"
        first.formats.formats.single().id = "mutated-first"
        (first.formats.formats.single().httpHeaders as MutableMap<String, String>)[
            "Authorization"
        ] = "mutated-first"

        val second = requireNotNull(
            repository.getVideoInfoBySuperXDetector(request, true, false, false)
        )
        assertEquals("Original", second.title)
        assertEquals("original-cookie", second.downloadUrls.single().headers["Cookie"])
        assertEquals("format-super-x-1", second.formats.formats.single().id)
        assertEquals(
            "original-authorization",
            second.formats.formats.single().httpHeaders?.get("Authorization")
        )

        second.title = "mutated-second"
        (second.downloadUrls.single().headers as MutableMap<String, String>)["Cookie"] =
            "mutated-second"
        second.formats.formats.single().id = "mutated-second"
        (second.formats.formats.single().httpHeaders as MutableMap<String, String>)[
            "Authorization"
        ] = "mutated-second"

        val third = requireNotNull(
            repository.getVideoInfoBySuperXDetector(request, true, false, false)
        )
        assertEquals("Original", third.title)
        assertEquals("original-cookie", third.downloadUrls.single().headers["Cookie"])
        assertEquals("format-super-x-1", third.formats.formats.single().id)
        assertEquals(
            "original-authorization",
            third.formats.formats.single().httpHeaders?.get("Authorization")
        )
        assertEquals(1, remote.superXCalls)
    }

    @Test
    fun explicitRefreshBypassesCacheAndUpdatesCachedResult() {
        val request = request()
        val first = requireNotNull(
            repository.getVideoInfoBySuperXDetector(request, true, false, false)
        )
        assertEquals("super-x-1", first.id)

        val refreshed = requireNotNull(
            repository.refreshVideoInfoBySuperXDetector(request, true, false, false)
        )
        assertEquals("super-x-2", refreshed.id)
        assertEquals(2, remote.superXCalls)

        val cachedAfterRefresh = requireNotNull(
            repository.getVideoInfoBySuperXDetector(request, true, false, false)
        )
        assertEquals("super-x-2", cachedAfterRefresh.id)
        assertEquals(2, remote.superXCalls)
    }

    @Test
    fun refreshReturningNull_invalidatesOldCacheAndNeverReturnsIt() {
        val request = request()
        requireNotNull(repository.getVideoInfoBySuperXDetector(request, true, false, false))
        assertEquals(1, remote.superXCalls)

        remote.superXResponder = { null }
        assertNull(repository.refreshVideoInfoBySuperXDetector(request, true, false, false))
        assertEquals(2, remote.superXCalls)

        // 后续普通检测不能再命中刷新前的旧缓存，必须重新访问远程。
        assertNull(repository.getVideoInfoBySuperXDetector(request, true, false, false))
        assertEquals(3, remote.superXCalls)
    }

    @Test
    fun refreshThrowing_invalidatesOldCacheAndRethrows() {
        val request = request()
        requireNotNull(repository.getVideoInfoBySuperXDetector(request, true, false, false))
        assertEquals(1, remote.superXCalls)

        remote.superXResponder = { throw IllegalStateException("refresh-failed") }
        try {
            repository.refreshVideoInfoBySuperXDetector(request, true, false, false)
            fail("Expected refresh exception to propagate")
        } catch (expected: IllegalStateException) {
            assertEquals("refresh-failed", expected.message)
        }
        assertEquals(2, remote.superXCalls)

        remote.superXResponder = { call -> remote.videoInfo("fresh-$call") }
        val next = requireNotNull(
            repository.getVideoInfoBySuperXDetector(request, true, false, false)
        )
        assertEquals("fresh-3", next.id)
        assertEquals(3, remote.superXCalls)
    }

    @Test
    fun staleOrdinaryDetectionCannotOverwriteNewerRefreshResult() {
        val request = request()
        val ordinaryEnteredRemote = CountDownLatch(1)
        val releaseOrdinary = CountDownLatch(1)
        remote.superXResponder = { call ->
            when (call) {
                1 -> {
                    ordinaryEnteredRemote.countDown()
                    assertTrue(releaseOrdinary.await(5, TimeUnit.SECONDS))
                    remote.videoInfo("old-ordinary")
                }

                2 -> remote.videoInfo("new-refresh")
                else -> remote.videoInfo("extra-$call")
            }
        }

        val executor = Executors.newFixedThreadPool(2)
        try {
            val ordinaryFuture = executor.submit<VideoInfo?> {
                repository.getVideoInfoBySuperXDetector(request, true, false, false)
            }
            assertTrue(ordinaryEnteredRemote.await(5, TimeUnit.SECONDS))

            val refreshed = requireNotNull(
                repository.refreshVideoInfoBySuperXDetector(request, true, false, false)
            )
            assertEquals("new-refresh", refreshed.id)

            releaseOrdinary.countDown()
            val ordinaryResult = ordinaryFuture.get(5, TimeUnit.SECONDS)
            assertEquals("old-ordinary", ordinaryResult?.id)

            // 旧普通检测较晚返回后，缓存必须仍保留主动刷新的较新结果。
            val cached = requireNotNull(
                repository.getVideoInfoBySuperXDetector(request, true, false, false)
            )
            assertEquals("new-refresh", cached.id)
            assertEquals(2, remote.superXCalls)
        } finally {
            releaseOrdinary.countDown()
            executor.shutdownNow()
        }
    }

    private fun request(cookie: String = "", referer: String = ""): Request {
        return Request.Builder()
            .url(MEDIA_URL)
            .apply {
                if (cookie.isNotEmpty()) header("Cookie", cookie)
                if (referer.isNotEmpty()) header("Referer", referer)
            }
            .get()
            .build()
    }

    private fun proxy(password: String, type: ProxyType): Proxy {
        return Proxy(
            id = "proxy-id",
            host = "127.0.0.1",
            port = "8888",
            user = "user",
            password = password,
            type = type
        )
    }

    private class CountingRemoteRepository : VideoRepository {
        var regularCalls = 0
            private set
        private val superXCallCount = AtomicInteger(0)
        val superXCalls: Int get() = superXCallCount.get()

        var superXResponder: (Int) -> VideoInfo? = { call -> videoInfo("super-x-$call") }

        override fun getVideoInfoBySuperXDetector(
            url: Request,
            isM3u8: Boolean,
            isMpd: Boolean,
            isAudioCheck: Boolean
        ): VideoInfo? {
            val call = superXCallCount.incrementAndGet()
            return superXResponder(call)
        }

        override fun getVideoInfo(
            url: Request,
            isM3u8OrMpd: Boolean,
            isAudioCheck: Boolean
        ): VideoInfo {
            regularCalls++
            return videoInfo("regular-$regularCalls")
        }

        override fun saveVideoInfo(videoInfo: VideoInfo) = Unit

        fun videoInfo(id: String): VideoInfo {
            return VideoInfo(
                id = id,
                title = "Original",
                downloadUrls = listOf(
                    DownloadRequestData(
                        url = MEDIA_URL,
                        headers = linkedMapOf("Cookie" to "original-cookie")
                    )
                ),
                formats = VideFormatEntityList(
                    listOf(
                        VideoFormatEntity(
                            id = "format-$id",
                            formatId = "hls-main",
                            httpHeaders = linkedMapOf(
                                "Authorization" to "original-authorization"
                            )
                        )
                    )
                )
            )
        }
    }

    private companion object {
        const val MEDIA_URL = "https://cdn.example/media.mp4"
    }

    @Test
    fun ordinaryExceptionReleasesPendingVersionAndPropagates() {
        remote.superXResponder = { throw IllegalStateException("ordinary failure") }
        try {
            repository.getVideoInfoBySuperXDetector(request(), true, false, false)
            fail("Expected ordinary failure")
        } catch (expected: IllegalStateException) {
            assertEquals("ordinary failure", expected.message)
        }
        assertEquals(0, repository.pendingSuperXCacheWrites())
    }

    @Test
    fun ordinaryExceptionCannotClearNewerRefreshInFlight() {
        val req = request()
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        remote.superXResponder = { call ->
            if (call == 1) {
                started.countDown()
                assertTrue(finish.await(5, TimeUnit.SECONDS))
                throw IllegalStateException("older")
            }
            finish.countDown()
            remote.videoInfo("refresh")
        }
        try {
            val old = executor.submit<VideoInfo?> {
                repository.getVideoInfoBySuperXDetector(req, true, false, false)
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            remote.superXResponder = {
                finish.countDown()
                try {
                    old.get(5, TimeUnit.SECONDS)
                    fail("Expected old request to throw")
                } catch (expected: java.util.concurrent.ExecutionException) {
                    assertEquals("older", expected.cause?.message)
                }
                assertEquals(1, repository.pendingSuperXCacheWrites())
                remote.videoInfo("refresh")
            }
            repository.refreshVideoInfoBySuperXDetector(req, true, false, false)
            assertEquals(0, repository.pendingSuperXCacheWrites())
            assertEquals("refresh", repository.getVideoInfoBySuperXDetector(req, true, false, false)?.id)
            assertEquals(2, remote.superXCalls)
        } finally {
            finish.countDown()
            executor.shutdownNow()
        }
    }
}
