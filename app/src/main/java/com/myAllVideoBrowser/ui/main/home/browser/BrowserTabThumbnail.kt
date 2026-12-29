package com.myAllVideoBrowser.ui.main.home.browser

import com.myAllVideoBrowser.ui.main.home.browser.webTab.WebTab
import com.myAllVideoBrowser.util.BrowserThumbnailPersistence
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Only the tab still displaying this capture may accept its stored path. */
internal fun persistBrowserThumbnail(
    scope: CoroutineScope,
    snapshot: WebTab,
    current: () -> WebTab?,
    publish: (WebTab) -> Unit,
    io: CoroutineDispatcher = Dispatchers.IO
) {
    val bitmap = snapshot.getPageThumbnail() ?: return
    val id = snapshot.id
    val url = snapshot.getUrl()
    scope.launch {
        BrowserThumbnailPersistence.persist(id, bitmap, io) { path ->
            val latest = current() ?: return@persist null
            if (latest.id != id || latest.getUrl() != url || latest.getPageThumbnail() !== bitmap) {
                return@persist null
            }
            val previous = latest.getPageThumbnailPath()
            publish(latest.copyWith(pageThumbnail = null, pageThumbnailPath = path))
            BrowserThumbnailPersistence.Published(previous)
        }
    }
}
