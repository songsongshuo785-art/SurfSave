package com.myAllVideoBrowser.util

import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Write on IO and offer the completed path to the owner on the caller's dispatcher. */
internal object BrowserThumbnailPersistence {
    data class Published(val previousPath: String?)

    suspend fun persist(
        tabId: String,
        bitmap: Bitmap,
        io: CoroutineDispatcher = Dispatchers.IO,
        publishIfCurrent: (String) -> Published?
    ) {
        var path: String? = null
        var published: Published? = null
        try {
            // Keep the path even if cancellation wins the dispatcher hand-off.
            withContext(io) { path = BrowserThumbnailStore.save(tabId, bitmap) }
            published = publishIfCurrent(path ?: return)
        } finally {
            val obsolete = if (published == null) path else published.previousPath?.takeUnless { it == path }
            if (obsolete != null) {
                withContext(NonCancellable + io) { BrowserThumbnailStore.delete(obsolete) }
            }
        }
    }
}
