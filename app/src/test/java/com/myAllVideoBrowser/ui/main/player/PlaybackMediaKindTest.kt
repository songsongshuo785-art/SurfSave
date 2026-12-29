package com.myAllVideoBrowser.ui.main.player

import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PlaybackMediaKindTest {
    @Test fun autoRefreshKeepsTheDirectFormatEvenWhenIdsCollide() {
        val direct = VideoFormatEntity(formatId = "720", url = "https://cdn.example/video.mp4", height = 720)
        val other = direct.copy(url = "https://cdn.example/index.m3u8")
        assertSame(direct, PlaybackFormatRefreshMatcher.find(
            listOf(other, direct), "720", 720, PlaybackMediaKind.AUTO
        ))
        assertEquals(null, PlaybackFormatRefreshMatcher.find(listOf(other), "720", 720, PlaybackMediaKind.AUTO))
    }

    @Test fun authorizationRefreshUsesTheSelectedExtractorInsteadOfTheMergedPage() {
        for (status in listOf(401, 403)) {
            assertEquals(PlaybackFailureKind.HTTP_AUTHORIZATION, PlaybackFailureClassifier.classify("", status))
            val target = PlaybackRefreshSourceResolver.resolve(
                PlaybackRefreshPlanResolver.resolve(false, PlaybackMediaKind.HLS),
                "https://page.example/", "https://other.example/a", "https://cdn.example/playlist",
                "https://extract.example/post"
            )
            assertEquals("https://extract.example/post", target)
        }
    }

    @Test
    fun noExtensionStream_usesYtDlpProtocol() {
        assertEquals(
            PlaybackMediaKind.HLS,
            PlaybackMediaKindResolver.resolve(
                VideoFormatEntity(
                    url = "https://cdn.example/api/play?id=1",
                    protocol = "m3u8_native"
                )
            )
        )
        assertEquals(
            PlaybackMediaKind.DASH,
            PlaybackMediaKindResolver.resolve(
                VideoFormatEntity(
                    url = "https://cdn.example/api/play?id=2",
                    protocol = "http_dash_segments"
                )
            )
        )
    }

    @Test
    fun refreshMatcher_prefersStableFormatIdThenResolution() {
        val exact = VideoFormatEntity(formatId = "hls-720", protocol = "m3u8", url = "https://a/exact")
        val sameHeight = VideoFormatEntity(formatId = "changed", height = 720, protocol = "m3u8", url = "https://a/height")

        assertSame(
            exact,
            PlaybackFormatRefreshMatcher.find(
                listOf(sameHeight, exact), "hls-720", 720, PlaybackMediaKind.HLS
            )
        )
        assertSame(
            sameHeight,
            PlaybackFormatRefreshMatcher.find(
                listOf(sameHeight), "missing", 720, PlaybackMediaKind.HLS
            )
        )
    }

    @Test
    fun refreshPlan_keepsOriginalDetectorAndManifestKind() {
        assertEquals(
            PlaybackRefreshPlan(
                useSuperXDetector = true,
                isHls = true,
                isDash = false
            ),
            PlaybackRefreshPlanResolver.resolve(
                detectedBySuperX = true,
                mediaKind = PlaybackMediaKind.HLS
            )
        )
        assertEquals(
            PlaybackRefreshPlan(
                useSuperXDetector = false,
                isHls = false,
                isDash = true
            ),
            PlaybackRefreshPlanResolver.resolve(
                detectedBySuperX = false,
                mediaKind = PlaybackMediaKind.DASH
            )
        )
    }

    @Test
    fun failureClassifier_distinguishesHttpDecoderAndDrm() {
        assertEquals(
            PlaybackFailureKind.HTTP_AUTHORIZATION,
            PlaybackFailureClassifier.classify("ERROR_CODE_IO_BAD_HTTP_STATUS", 403)
        )
        assertEquals(
            PlaybackFailureKind.DECODER,
            PlaybackFailureClassifier.classify("ERROR_CODE_DECODER_INIT_FAILED", null)
        )
        assertEquals(
            PlaybackFailureKind.DRM,
            PlaybackFailureClassifier.classify("ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED", null)
        )
    }
}
