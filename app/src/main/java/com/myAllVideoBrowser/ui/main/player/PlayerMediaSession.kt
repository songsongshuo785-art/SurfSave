package com.myAllVideoBrowser.ui.main.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.myAllVideoBrowser.data.repository.PlaybackPositionStore
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.MediaRequestHeaderInterceptor
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient

/** One player and one selected input. Refresh and surface recovery share the same session. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class PlayerMediaSession(
    context: Context,
    private val okHttpClient: OkHttpProxyClient,
    positionStore: PlaybackPositionStore,
    initial: PlaybackInput,
    seekIncrementMs: Long
) {
    private val context = context.applicationContext
    var input = initial
        private set
    val player: ExoPlayer = ExoPlayer.Builder(this.context)
        .setRenderersFactory(createRenderFactory())
        .setMediaSourceFactory(createMediaFactory(
            initial.headers, initial.url.toString().startsWith("http"), initial.url.toString()
        ))
        .setTrackSelector(DefaultTrackSelector(this.context))
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setSeekBackIncrementMs(seekIncrementMs)
        .setSeekForwardIncrementMs(seekIncrementMs)
        .build()
    val positions = PlaybackPositionSession(player, positionStore, initial)
    private var released = false

    fun start() {
        check(!released)
        val media = createMediaSource(input.url, input.headers)
        val restore = positions.initialPlaybackPositionMs
        if (restore == null) player.setMediaSource(media) else player.setMediaSource(media, restore)
        player.prepare()
        player.playWhenReady = true
    }

    fun reprepare(next: PlaybackInput, position: Long, play: Boolean, resetSurface: Boolean = false) {
        check(!released)
        input = next
        positions.beforeReprepare(position)
        player.stop()
        if (resetSurface) player.clearMediaItems()
        player.setMediaSource(createMediaSource(input.url, input.headers), position)
        player.prepare()
        player.playWhenReady = play
    }

    fun release() {
        if (released) return
        released = true
        player.release()
    }

    private fun createRenderFactory(): RenderersFactory {
        return DefaultRenderersFactory(context.applicationContext)
            .setExtensionRendererMode(EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
    }

    private fun createMediaFactory(
        headers: Map<String, String>,
        isHttp: Boolean,
        credentialOriginUrl: String = ""
    ): DefaultMediaSourceFactory {
        val dataSourceFactory: DataSource.Factory = if (isHttp) {
            val client = okHttpClient.getProxyOkHttpClient()
                .newBuilder()
                .addNetworkInterceptor(
                    MediaRequestHeaderInterceptor(headers, credentialOriginUrl)
                )
                .build()
            OkHttpDataSource.Factory(client)
        } else {
            DefaultDataSource.Factory(context)
        }

        return DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory)
    }

    private fun buildMediaItem(url: Uri): MediaItem {
        return MediaItem.Builder()
            .setUri(url)
            .apply {
                when (input.kind) {
                    PlaybackMediaKind.HLS -> setMimeType(MimeTypes.APPLICATION_M3U8)
                    PlaybackMediaKind.DASH -> setMimeType(MimeTypes.APPLICATION_MPD)
                    PlaybackMediaKind.AUTO -> Unit
                }
            }
            .build()
    }

    private fun createMediaSource(url: Uri, headers: Map<String, String>): MediaSource {
        if (url.toString().startsWith("http")) {
            AppLogger.d(
                "PLAYER_SOURCE: mediaHost=${url.host ?: "unknown"} " +
                    "headers=${headers.keys.sorted().joinToString(",").ifBlank { "none" }}"
            )
        }
        return createMediaFactory(
            headers,
            url.toString().startsWith("http"),
            url.toString()
        ).createMediaSource(buildMediaItem(url))
    }
}
