package com.myAllVideoBrowser.ui.main.player

import androidx.media3.common.Player

/** Lifecycle state has no view reference. A late timeout may only recover its own surface. */
internal class PlayerPresentation {
    private var stopped: ForegroundPlaybackSnapshot? = null
    private var pending: ForegroundPlaybackSnapshot? = null
    private var generation = 0L
    private var pipListener: Player.Listener? = null
    private var closed = false
    var inPip = false
        private set
    val isStopped: Boolean get() = stopped != null

    fun stop(player: Player): Boolean {
        if (closed || isStopped) return false
        stopped = PlayerForegroundPolicy.capture(
            player.currentPosition, player.playWhenReady, player.playbackState
        )
        pending = null
        generation++
        return true
    }

    fun start(): Long? {
        val snapshot = stopped ?: return null
        stopped = null
        pending = snapshot
        return ++generation
    }

    fun pendingStart(ticket: Long): ForegroundPlaybackSnapshot? =
        pending?.takeIf { ticket == generation && !closed }

    fun firstFrame() {
        pending = null
    }

    fun claimTimeout(ticket: Long): ForegroundPlaybackSnapshot? {
        val snapshot = pendingStart(ticket) ?: return null
        pending = null
        return snapshot
    }

    fun setPip(player: Player, enabled: Boolean, updateActions: () -> Unit) {
        if (closed || enabled == inPip) return
        inPip = enabled
        pipListener?.let(player::removeListener)
        pipListener = if (enabled) object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!closed && inPip && pipListener === this) updateActions()
            }
        }.also(player::addListener) else null
    }

    fun close(player: Player) {
        setPip(player, false) {}
        closed = true
        pending = null
        stopped = null
        generation++
    }
}
