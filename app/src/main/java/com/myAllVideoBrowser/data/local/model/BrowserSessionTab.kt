package com.myAllVideoBrowser.data.local.model

/** Persisted field names are shared with preference backups and migration archives. */
data class BrowserSessionTab(
    val id: String,
    val url: String,
    val title: String?,
    val faviconBase64: String?,
    val thumbnailPath: String?
)
