package com.myAllVideoBrowser.ui.main.home.browser.webTab

import android.app.Application
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.VideoFormatUi
import com.myAllVideoBrowser.util.media.DownloadStrategy
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MixedFormatPlaybackTest {
    private val page = "https://page.example/watch"
    private val hls = VideoFormatEntity(
        formatId = "hls-720", url = "https://media.example/playlist.m3u8",
        downloadStrategy = DownloadStrategy.HLS_MANIFEST.name
    )
    private val dash = VideoFormatEntity(
        formatId = "mpd-1080", url = "https://media.example/video.mpd",
        downloadStrategy = DownloadStrategy.DASH_MANIFEST.name
    )
    private val direct = VideoFormatEntity(
        formatId = "direct", url = "https://media.example/movie.mp4",
        downloadStrategy = DownloadStrategy.DIRECT_HTTP.name
    )
    private val extracted = VideoFormatEntity(
        formatId = "137", url = "https://media.example/adaptive.m3u8",
        downloadStrategy = DownloadStrategy.YTDLP_FORMAT.name, extractorInputUrl = page
    )

    @Test fun hlsAndDirectUseSelectedStrategy() = verifyBothOrders(hls, direct)
    @Test fun dashAndDirectUseSelectedStrategy() = verifyBothOrders(dash, direct)
    @Test fun hlsAndExtractorUseSelectedStrategy() = verifyBothOrders(hls, extracted)

    private fun verifyBothOrders(manifest: VideoFormatEntity, other: VideoFormatEntity) {
        for (formats in listOf(listOf(manifest, other), listOf(other, manifest))) {
            val video = VideoInfo(
                originalUrl = page, isDetectedBySuperX = true,
                formats = VideFormatEntityList(formats)
            )
            for (selected in listOf(manifest, other, manifest)) {
                val method = WebTabFragment::class.java.getDeclaredMethod(
                    "createBrowserPlaybackRequest", VideoInfo::class.java, String::class.java,
                    Boolean::class.javaPrimitiveType
                ).apply { isAccessible = true }
                val request = method.invoke(
                    WebTabFragment.newInstance(), video, VideoFormatUi.selectionKey(video, selected), true
                )!!
                fun result(name: String) = request.javaClass.getDeclaredField(name)
                    .apply { isAccessible = true }.get(request)
                assertEquals(selected.url, result("mediaUrl"))
                assertEquals(selected == manifest, result("detectedBySuperX"))
                assertEquals(if (selected == manifest) "" else page, result("sourcePageUrl"))
            }
        }
    }
}
