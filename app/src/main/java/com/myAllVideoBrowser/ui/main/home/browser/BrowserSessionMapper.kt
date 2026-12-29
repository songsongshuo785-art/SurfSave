package com.myAllVideoBrowser.ui.main.home.browser

import android.graphics.BitmapFactory
import android.util.Base64
import com.myAllVideoBrowser.data.local.model.BrowserSessionTab
import com.myAllVideoBrowser.ui.main.home.browser.webTab.WebTab
import com.myAllVideoBrowser.util.FaviconUtils

/** The home tab exists only in the UI. Stored indices still count it as index zero. */
internal object BrowserSessionMapper {
    fun snapshot(tabs: List<WebTab>): List<BrowserSessionTab> = tabs.mapNotNull { tab ->
        if (tab.isHome()) return@mapNotNull null
        val webView = tab.getWebView()
        val url = webView?.url ?: tab.getUrl()
        if (!url.startsWith("http")) return@mapNotNull null
        BrowserSessionTab(
            id = tab.id,
            url = url,
            title = webView?.title ?: tab.getTitle(),
            faviconBase64 = FaviconUtils.bitmapToBytes(tab.getFavicon())
                .takeIf { it.isNotEmpty() }
                ?.let { Base64.encodeToString(it, Base64.NO_WRAP) },
            thumbnailPath = tab.getPageThumbnailPath()
        )
    }

    fun restore(tabs: List<BrowserSessionTab>): List<WebTab> = tabs.mapNotNull { saved ->
        if (!saved.url.startsWith("http")) return@mapNotNull null
        WebTab(
            url = saved.url,
            title = saved.title,
            iconBytes = saved.faviconBase64
                ?.let { Base64.decode(it, Base64.DEFAULT) }
                ?.let { BitmapFactory.decodeByteArray(it, 0, it.size) },
            pageThumbnailPath = saved.thumbnailPath,
            id = saved.id
        )
    }
}
