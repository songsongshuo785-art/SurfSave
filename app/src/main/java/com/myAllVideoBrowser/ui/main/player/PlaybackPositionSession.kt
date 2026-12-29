package com.myAllVideoBrowser.ui.main.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import com.myAllVideoBrowser.data.repository.PlaybackPositionStore
import com.myAllVideoBrowser.util.AppLogger

internal enum class PlaybackSaveReason {
    PERIODIC,
    PLAYER_BACK,
    HOST_PAUSED,
    HOST_STOPPED,
    PLAYBACK_ENDED,
    DESTROY_VIEW
}

/** Reads a trusted Media3 timeline and owns the original progress key across URL refreshes. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class PlaybackPositionSession(
    private val player: Player,
    private val playbackPositionStore: PlaybackPositionStore,
    input: PlaybackInput
) {
    private val playbackSource = input.source
    private val playbackDeclaredLive = input.live
    private val playbackMediaKind = input.kind
    private val playbackPositionKey: String
    private val playbackWindow = Timeline.Window()
    private var initialRestoreValidated = false
    var initialPlaybackPositionMs: Long? = null
        private set

    init {
        val url = input.url
        playbackPositionKey = PlaybackPositionKey.forMedia(
            source = playbackSource,
            mediaUrl = url.toString(),
            mediaIdentity = input.identity,
            mediaKind = playbackMediaKind
        )
        migrateLegacyPlaybackPosition(url)
        val savedPosition = playbackPositionStore.get(playbackPositionKey)
        val restoreDecision = PlaybackPositionPolicy.restore(
            saved = savedPosition,
            currentDurationMs = 0L,
            declaredLive = playbackDeclaredLive
        )
        if (restoreDecision.shouldClear) playbackPositionStore.remove(playbackPositionKey)
        initialPlaybackPositionMs = restoreDecision.positionMs
        initialRestoreValidated = false
        AppLogger.d(
            "PLAYER_POSITION: action=RESTORE_READ key=${playbackPositionStore.shortId(playbackPositionKey)} " +
                "restored=${restoreDecision.positionMs ?: -1L} clear=${restoreDecision.shouldClear} " +
                "declaredLive=$playbackDeclaredLive kind=$playbackMediaKind"
        )
    }

    fun beforeReprepare(requestedStartMs: Long) {
        initialPlaybackPositionMs = PlaybackPositionGate.pendingRestoreAfterReprepare(
            validated = initialRestoreValidated,
            pendingRestoreMs = initialPlaybackPositionMs,
            requestedStartMs = requestedStartMs
        )
    }

    private data class PlaybackSnapshot(
        val playbackState: Int,
        val timelineEmpty: Boolean,
        val windowIsPlaceholder: Boolean,
        val windowIsDynamic: Boolean,
        val media3IsLive: Boolean,
        val media3IsSeekable: Boolean,
        val positionMs: Long,
        val durationMs: Long
    )

    /**
     * 旧版本本地 key 是 `local:<uri>`；新版本优先 `local-download:<ProgressInfo.id>`。
     * 新 key 无记录时尝试搬运旧记录，旧 key 删除；新 key 已有记录则不覆盖。
     */
    private fun migrateLegacyPlaybackPosition(url: Uri) {
        if (playbackSource != VideoPlayerFragment.SOURCE_VIDEO_LIBRARY) return
        if (!playbackPositionKey.startsWith("local-download:")) return
        if (playbackPositionStore.get(playbackPositionKey) != null) return
        val legacyKey = PlaybackPositionKey.legacyLocalKey(url.toString())
        if (playbackPositionStore.get(legacyKey) == null) return
        val moved = playbackPositionStore.move(legacyKey, playbackPositionKey)
        AppLogger.d(
            "PLAYER_POSITION: action=${if (moved) "LEGACY_MIGRATION_HIT" else "LEGACY_MIGRATION_MISS"} " +
                "key=${playbackPositionStore.shortId(playbackPositionKey)}"
        )
    }


    /**
     * 采集"可信播放快照"。
     *
     * Timeline 为空时 media3 的 `currentPosition` 返回的是 `setMediaSource(source, startMs)`
     * 请求的起始位置（masking position），`clearMediaItems()` 之后还会变成 0；占位窗口
     * 同样没有真实位置。这里如实标注这些状态，由 [PlaybackPositionGate] 决定是否落库。
     */
    private fun trustedPlaybackSnapshot(): PlaybackSnapshot {
        val playbackState = player.playbackState
        val timeline = player.currentTimeline
        val timelineEmpty = timeline.isEmpty
        var windowIsPlaceholder = !timelineEmpty
        var windowIsDynamic = false
        var media3IsLive = false
        var media3IsSeekable = false
        var position = 0L
        if (!timelineEmpty) {
            val index = player.currentMediaItemIndex
            val window = if (index == C.INDEX_UNSET || index < 0 || index >= timeline.windowCount) {
                null
            } else {
                timeline.getWindow(index, playbackWindow)
            }
            windowIsPlaceholder = window == null || window.isPlaceholder
            if (window != null) {
                windowIsDynamic = window.isDynamic
                media3IsLive = window.isLive
                media3IsSeekable = window.isSeekable
            }
            if (!windowIsPlaceholder) {
                // 不在这里钳位：Gate 必须看到真实的非法值（media3 的 C.TIME_UNSET /
                // 负值）才能 SKIP；钳成 0 会让 force=true 的退出保存把已有进度写成 0。
                position = player.currentPosition
            }
        }
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        return PlaybackSnapshot(
            playbackState = playbackState,
            timelineEmpty = timelineEmpty,
            windowIsPlaceholder = windowIsPlaceholder,
            windowIsDynamic = windowIsDynamic,
            media3IsLive = media3IsLive,
            media3IsSeekable = media3IsSeekable,
            positionMs = position,
            durationMs = duration
        )
    }

    /**
     * 一次性初始恢复复核，见 [PlaybackPositionGate.evaluateInitialRestore]。
     *
     * 静态源在真实时长未知时返回 DEFER，此时不消耗 [initialRestoreValidated]，
     * 等 READY（或下一次 Timeline 变化）再复核。
     */
    fun validateRestore() {
        val restoredPosition = initialPlaybackPositionMs ?: return
        if (initialRestoreValidated) return
        val snapshot = trustedPlaybackSnapshot()
        if (snapshot.timelineEmpty || snapshot.windowIsPlaceholder) return
        val veto = PlaybackPositionGate.evaluateInitialRestore(
            declaredLive = playbackDeclaredLive,
            windowIsDynamic = snapshot.windowIsDynamic,
            restoredPositionMs = restoredPosition,
            durationMs = snapshot.durationMs
        )
        if (veto == PlaybackPositionGate.RestoreVeto.DEFER) return
        initialRestoreValidated = true
        when (veto) {
            PlaybackPositionGate.RestoreVeto.KEEP -> Unit
            PlaybackPositionGate.RestoreVeto.RESET_TO_DEFAULT -> {
                AppLogger.d(
                    "PLAYER_POSITION: action=RESET_RESTORE " +
                        "cause=${if (playbackDeclaredLive) "DECLARED_LIVE" else "DYNAMIC_WINDOW"} " +
                        "restored=$restoredPosition dynamic=${snapshot.windowIsDynamic} " +
                        "media3Live=${snapshot.media3IsLive} key=${playbackPositionStore.shortId(playbackPositionKey)}"
                )
                player.seekToDefaultPosition()
            }
            PlaybackPositionGate.RestoreVeto.CLEAR_AND_RESET -> {
                playbackPositionStore.remove(playbackPositionKey)
                AppLogger.d(
                    "PLAYER_POSITION: action=RESET_RESTORE cause=NEAR_END " +
                        "restored=$restoredPosition duration=${snapshot.durationMs} " +
                        "key=${playbackPositionStore.shortId(playbackPositionKey)}"
                )
                player.seekToDefaultPosition()
            }
            PlaybackPositionGate.RestoreVeto.DEFER -> Unit
        }
    }

    /**
     * 落库前必经 [PlaybackPositionGate]：
     * Timeline 未建立 / 占位窗口 / 已 stop / 业务直播 / 非法位置一律不写。
     * media3 的 live 判断只进日志，不再阻断保存。
     */
    fun persist(force: Boolean, reason: PlaybackSaveReason) {
        if (playbackPositionKey.isBlank()) return

        val snapshot = trustedPlaybackSnapshot()
        val result = PlaybackPositionGate.evaluate(
            declaredLive = playbackDeclaredLive,
            playbackState = snapshot.playbackState,
            timelineEmpty = snapshot.timelineEmpty,
            windowIsPlaceholder = snapshot.windowIsPlaceholder,
            positionMs = snapshot.positionMs,
            durationMs = snapshot.durationMs,
            force = force
        )
        val key = playbackPositionStore.shortId(playbackPositionKey)
        when (result.action) {
            PlaybackPositionGate.Action.SAVE -> {
                playbackPositionStore.save(
                    playbackPositionKey,
                    snapshot.positionMs,
                    snapshot.durationMs
                )
                AppLogger.d(
                    "PLAYER_POSITION: action=SAVE reason=$reason key=$key " +
                        "position=${snapshot.positionMs} duration=${snapshot.durationMs} " +
                        "state=${playbackStateName(snapshot.playbackState)} declaredLive=$playbackDeclaredLive " +
                        "media3Live=${snapshot.media3IsLive} dynamic=${snapshot.windowIsDynamic} " +
                        "seekable=${snapshot.media3IsSeekable} timelineEmpty=${snapshot.timelineEmpty} " +
                        "placeholder=${snapshot.windowIsPlaceholder}"
                )
            }
            PlaybackPositionGate.Action.SKIP -> {
                AppLogger.d(
                    "PLAYER_POSITION: action=SKIP reason=$reason cause=${result.cause} key=$key " +
                        "position=${snapshot.positionMs} duration=${snapshot.durationMs} " +
                        "state=${playbackStateName(snapshot.playbackState)} declaredLive=$playbackDeclaredLive " +
                        "media3Live=${snapshot.media3IsLive} dynamic=${snapshot.windowIsDynamic} " +
                        "seekable=${snapshot.media3IsSeekable} timelineEmpty=${snapshot.timelineEmpty} " +
                        "placeholder=${snapshot.windowIsPlaceholder}"
                )
            }
            PlaybackPositionGate.Action.CLEAR -> {
                playbackPositionStore.remove(playbackPositionKey)
                AppLogger.d(
                    "PLAYER_POSITION: action=CLEAR reason=$reason cause=${result.cause} key=$key " +
                        "position=${snapshot.positionMs} duration=${snapshot.durationMs} " +
                        "state=${playbackStateName(snapshot.playbackState)}"
                )
            }
        }
    }

    private fun playbackStateName(playbackState: Int): String = when (playbackState) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($playbackState)"
    }
}
