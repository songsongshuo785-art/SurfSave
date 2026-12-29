package com.myAllVideoBrowser.data.local.model

data class SavedPlaybackPosition(
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtMs: Long
)
