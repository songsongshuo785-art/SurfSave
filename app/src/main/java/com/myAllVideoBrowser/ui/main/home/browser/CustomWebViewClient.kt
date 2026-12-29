package com.myAllVideoBrowser.ui.main.home.browser

import android.graphics.Bitmap
import android.os.Build
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.lifecycle.viewModelScope
import com.myAllVideoBrowser.data.local.room.entity.HistoryItem
import com.myAllVideoBrowser.contentblock.BrowserResourceTypeResolver
import com.myAllVideoBrowser.contentblock.BlockedResourceResponseFactory
import com.myAllVideoBrowser.contentblock.BrowserResourceType
import com.myAllVideoBrowser.contentblock.ContentBlockCoordinator
import com.myAllVideoBrowser.contentblock.ContentBlockDecision
import com.myAllVideoBrowser.contentblock.ContentBlockRequest
import com.myAllVideoBrowser.contentblock.ContentBlockRequestSource
import com.myAllVideoBrowser.ui.main.history.HistoryViewModel
import com.myAllVideoBrowser.ui.main.settings.SettingsViewModel
import com.myAllVideoBrowser.util.FaviconUtils
import com.myAllVideoBrowser.util.network.BrowserUserAgent
import com.myAllVideoBrowser.util.proxy_utils.CustomProxyController
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.myAllVideoBrowser.ui.main.home.browser.detectedVideos.IVideoDetector
import com.myAllVideoBrowser.ui.main.home.browser.webTab.WebTab
import com.myAllVideoBrowser.ui.main.home.browser.webTab.WebTabViewModel
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.CookieUtils
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import com.myAllVideoBrowser.util.SingleLiveEvent
import io.reactivex.rxjava3.disposables.Disposable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

class CustomWebViewClient(
    private val tabViewModel: WebTabViewModel,
    private val settingsModel: SettingsViewModel,
    private val videoDetectionModel: IVideoDetector,
    private val historyModel: HistoryViewModel,
    private val okHttpProxyClient: OkHttpProxyClient,
    private val updateTabEvent: SingleLiveEvent<WebTab>,
    private val pageTabProvider: PageTabProvider,
    private val proxyController: CustomProxyController,
    private val contentBlockCoordinator: ContentBlockCoordinator,
    private val onNavigationStateChanged: () -> Unit = {},
    private val onRenderProcessLost: (WebView?, Boolean) -> Unit = { _, _ -> },
    private val onPageContextStarted: (String, String) -> Unit = { _, _ -> },
    private val onPageReady: (WebView) -> Unit = {},
    private val shouldBlockMainFrameNavigation: (String, Boolean, Boolean) -> Boolean =
        { _, _, _ -> false },
    private val pageGenerationProvider: () -> Long = { 0L },
    private val injectMediaProbe: (WebView) -> Unit = {}
) : WebViewClient() {
    var videoAlert: MaterialAlertDialogBuilder? = null
    private var lastSavedHistoryUrl: String = ""
    private var lastSavedTitleHistory: String = ""
    private var lastRegularCheckUrl = ""
    @Volatile
    private var currentPageUrl: String = ""
    private val regularJobsStorage = java.util.concurrent.ConcurrentHashMap<String, List<Disposable>>()
    private val requestInspector = MediaRequestInspector(settingsModel)

    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        val viewTitle = view?.title
        val title = tabViewModel.currentTitle.get()
        val userAgent = view?.settings?.userAgentString ?: tabViewModel.userAgent.get()

        if (url != null && url != currentPageUrl) {
            currentPageUrl = url
            val pageTab = pageTabProvider.getPageTab(tabViewModel.thisTabIndex.get())
            onPageContextStarted(pageTab.id, url)
            view?.let(onPageReady)
        }

        if (url != null && lastSavedHistoryUrl != url) {
            videoDetectionModel.onStartPage(
                url,
                userAgent ?: BrowserUserAgent.MOBILE
            )
            tabViewModel.onUpdateVisitedHistory(
                url,
                title,
                userAgent
            )
            historyModel.viewModelScope.launch(historyModel.executorSingleHistory) {
                val icon = try {
                    FaviconUtils.getEncodedFaviconFromUrl(
                        okHttpProxyClient.getProxyOkHttpClient(), url
                    )
                } catch (_: Throwable) {
                    null
                }
                saveUrlToHistory(url, icon, viewTitle ?: title)
            }
        }
        onNavigationStateChanged()
        super.doUpdateVisitedHistory(view, url, isReload)
    }

    override fun onReceivedHttpAuthRequest(
        view: WebView?, handler: HttpAuthHandler?, host: String?, realm: String?
    ) {
        if (proxyController.getCurrentRunningProxy().host == host) {
            val creds = proxyController.getProxyCredentials()

            if (handler != null && (creds.first.isNotEmpty() || creds.second.isNotEmpty())) {
                handler.proceed(creds.first, creds.second)
                return
            }
        }
        super.onReceivedHttpAuthRequest(view, handler, host, realm)
    }

    override fun shouldInterceptRequest(
        view: WebView?, request: WebResourceRequest?
    ): WebResourceResponse? {
        if (request == null || request.url == null) {
            return null
        }

        val url = request.url.toString()
        // Capture the document generation at event-receipt time on the WebView thread;
        // the main-thread coroutine below must not re-read a newer page's generation.
        val eventGeneration = pageGenerationProvider()
        val pageUrl = currentPageUrl.ifBlank { url }
        val resourceType = BrowserResourceTypeResolver.resolve(
            url,
            request.requestHeaders,
            request.isForMainFrame
        )
        val blockDecision = contentBlockCoordinator.evaluate(
            ContentBlockRequest(
                url = url,
                documentUrl = pageUrl,
                method = request.method,
                resourceType = resourceType,
                isMainFrame = request.isForMainFrame,
                source = ContentBlockRequestSource.WEB_VIEW
            )
        )
        if (blockDecision is ContentBlockDecision.Block) {
            return BlockedResourceResponseFactory.create(resourceType)
        }
        val inspection = requestInspector.inspect(
            url,
            pageUrl
        )

        if (inspection.shouldInspectMedia) {
            val requestWithCookies = try {
                withPageOrigin(
                    CookieUtils.webResourceRequestToOkHttpRequest(request),
                    pageUrl,
                    url
                )
            } catch (_: Throwable) {
                null
            }
            AppLogger.d(
                "DETECTION_SOURCE: source=webview_intercept " +
                    "pageHost=${pageUrl.toHttpUrlOrNull()?.host ?: "unknown"} " +
                    "mediaHost=${request.url.host ?: "unknown"} " +
                    "stream=${inspection.shouldCheckStream} regular=${inspection.shouldCheckRegular} " +
                    "headers=${requestWithCookies?.headers?.names()?.sorted()?.joinToString(",")?.ifBlank { "none" } ?: "none"}"
            )
            when {

                inspection.shouldCheckStream -> {
                    if (requestWithCookies != null) {
                        historyModel.viewModelScope.launch(Dispatchers.Main) {
                            videoDetectionModel.verifyLinkStatus(
                                requestWithCookies,
                                tabViewModel.currentTitle.get(),
                                inspection.shouldProbeAsM3u8,
                                inspection.isMpd,
                                eventGeneration
                            )
                        }
                    }
                    if (inspection.shouldBlockStreamRequest) {
                        return BlockedResourceResponseFactory.create(BrowserResourceType.MEDIA)
                    }
                }

                else -> {
                    if (inspection.shouldCheckRegular) {
                        val currentUrl = pageUrl
                        historyModel.viewModelScope.launch(Dispatchers.Main) {
                            if (eventGeneration != pageGenerationProvider()) return@launch
                            if (currentUrl != lastRegularCheckUrl) {
                                regularJobsStorage.remove(lastRegularCheckUrl)?.forEach {
                                    it.dispose()
                                }
                                lastRegularCheckUrl = currentUrl
                            }
                            if (requestWithCookies != null) {
                                val disposable = videoDetectionModel.checkRegularVideoOrAudio(
                                    requestWithCookies,
                                    inspection.shouldCheckAudio,
                                    inspection.shouldCheckVideo
                                )
                                if (disposable != null) {
                                    regularJobsStorage.compute(currentUrl) { _, existing ->
                                        existing.orEmpty().filterNot { it.isDisposed } + disposable
                                    }
                                }
                            }
                        }
                        if (inspection.shouldInterruptResource) {
                            return BlockedResourceResponseFactory.create(BrowserResourceType.MEDIA)
                        }
                    }
                }
            }
        }

        return null
    }

    /** 为原生 OkHttp 媒体检测请求补齐页面 Origin（在 WebView 请求头缺失时）。 */
    private fun withPageOrigin(request: Request, pageUrl: String, mediaUrl: String): Request {
        val headers = MediaRequestHeaderPolicy.ensureOriginHeader(
            request.headers.toMap(),
            pageUrl,
            mediaUrl
        )
        return request.newBuilder().headers(headers.toHeaders()).build()
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        currentPageUrl = url
        onNavigationStateChanged()

        videoAlert = null
        val pageTab = pageTabProvider.getPageTab(tabViewModel.thisTabIndex.get())
        onPageContextStarted(pageTab.id, url)
        injectMediaProbe(view)
        val headers = pageTab.getHeaders() ?: emptyMap()
        val favi = pageTab.getFavicon() ?: view.favicon ?: favicon

        updateTabEvent.value = WebTab(
            url,
            view.title,
            favi,
            pageTab.getPageThumbnail(),
            pageTab.getPageThumbnailPath(),
            headers,
            view,
            id = pageTab.id,
            navigationPurpose = pageTab.navigationPurpose
        )
        tabViewModel.onStartPage(url, view.title)
    }

    override fun shouldOverrideUrlLoading(view: WebView, url: WebResourceRequest): Boolean {
        val target = url.url.toString()
        val scheme = url.url.scheme.orEmpty().lowercase()

        return when {
            scheme == "http" || scheme == "https" -> {
                if (shouldBlockMainFrameNavigation(target, url.hasGesture(), url.isForMainFrame)) {
                    AppLogger.d(
                        "Navigation: Blocked one automatic cross-site redirect after a captured download."
                    )
                    return true
                }
                if (url.isForMainFrame && !tabViewModel.isTabInputFocused.get()) {
                    tabViewModel.setTabTextInput(target)
                }
                false
            }

            scheme == "blob" || scheme == "data" || scheme == "about" || scheme == "file" -> {
                false
            }

            else -> {
                true
            }
        }
    }

    override fun onPageFinished(view: WebView, url: String) {
        super.onPageFinished(view, url)
        currentPageUrl = url
        onNavigationStateChanged()
        injectMediaProbe(view)
        onPageReady(view)
        tabViewModel.finishPage(url)
    }

    override fun onRenderProcessGone(
        view: WebView?, detail: RenderProcessGoneDetail?
    ): Boolean {
        val pageTab = pageTabProvider.getPageTab(tabViewModel.thisTabIndex.get())

        val webView = pageTab.getWebView()
        if (view == webView) {
            val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                detail?.didCrash() == true
            } else {
                true
            }
            onRenderProcessLost(view, didCrash)
            return true
        }

        return super.onRenderProcessGone(view, detail)
    }

    private suspend fun saveUrlToHistory(url: String, favicon: Bitmap?, title: String?) {
        val isTitleEmpty = title?.trim()?.isEmpty() == true

        if (!isTitleEmpty && lastSavedTitleHistory != title && lastSavedHistoryUrl != url && url.isNotEmpty() && !url.contains(
                "about:blank"
            )
        ) {
            lastSavedHistoryUrl = url
            lastSavedTitleHistory = title ?: ""

            val outputFavicon = FaviconUtils.bitmapToBytes(favicon)

            yield()

            historyModel.saveHistory(
                HistoryItem(
                    url = url, favicon = outputFavicon, title = title
                )
            )
        }
    }
}
