package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import android.webkit.CookieManager
import androidx.annotation.StringRes
import androidx.databinding.Observable
import androidx.databinding.Observable.OnPropertyChangedCallback
import androidx.databinding.ObservableBoolean
import androidx.databinding.ObservableField
import androidx.databinding.ObservableInt
import androidx.lifecycle.viewModelScope
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.local.model.VideoInfoWrapper
import com.myAllVideoBrowser.data.local.room.entity.DownloadRequestData
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.local.room.entity.toDownloadRequestData
import com.myAllVideoBrowser.data.repository.VideoRepository
import com.myAllVideoBrowser.ui.main.base.BaseViewModel
import com.myAllVideoBrowser.ui.main.home.browser.BrowserDownloadRequest
import com.myAllVideoBrowser.ui.main.home.browser.DownloadButtonState
import com.myAllVideoBrowser.ui.main.home.browser.DownloadButtonStateCanDownload
import com.myAllVideoBrowser.ui.main.home.browser.DownloadButtonStateCanNotDownload
import com.myAllVideoBrowser.ui.main.home.browser.DownloadButtonStateLoading
import com.myAllVideoBrowser.ui.main.home.browser.webTab.WebTabViewModel
import com.myAllVideoBrowser.ui.main.settings.SettingsViewModel
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.ContextUtils
import com.myAllVideoBrowser.util.CookieUtils
import com.myAllVideoBrowser.util.DiagnosticLogRedaction
import com.myAllVideoBrowser.util.SingleLiveEvent
import com.myAllVideoBrowser.util.UserFacingError
import com.myAllVideoBrowser.util.VideoFormatUi
import com.myAllVideoBrowser.util.contentLengthOrUnknown
import com.myAllVideoBrowser.util.media.BrowserMediaClassifier
import com.myAllVideoBrowser.util.media.ContentType
import com.myAllVideoBrowser.util.media.DownloadStrategy
import com.myAllVideoBrowser.util.media.adapters.telegram.TelegramPostResolution
import com.myAllVideoBrowser.util.network.BrowserUserAgent
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import com.myAllVideoBrowser.util.scheduler.BaseSchedulers
import com.myAllVideoBrowser.util.site_adapters.SiteAdapterAttachment
import com.myAllVideoBrowser.util.site_adapters.SiteAdapterAttachmentPolicy
import com.myAllVideoBrowser.util.site_adapters.SiteAdapterCandidate
import com.myAllVideoBrowser.util.site_adapters.SiteAdapterFormatMerge
import io.reactivex.rxjava3.disposables.Disposable
import java.net.HttpCookie
import java.net.URI
import java.net.URL
import java.util.LinkedHashSet
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

open class VideoDetectionTabViewModel @Inject constructor(
    private val videoRepository: VideoRepository,
    private val baseSchedulers: BaseSchedulers,
    private val okHttpProxyClient: OkHttpProxyClient,
) : BaseViewModel(), IVideoDetector {
    companion object {
        internal fun mergeTelegramResolvedVideo(existing: VideoInfo, resolved: VideoInfo) =
            DetectionCandidateMerger.mergeTelegramResolvedVideo(existing, resolved)

        internal fun isImageAlreadyDetected(existing: Collection<VideoInfo>, url: String): Boolean =
            DetectionCandidateMerger.isImageAlreadyDetected(existing, url)

        internal fun mediaIdentityUrls(info: VideoInfo) = DetectionCandidateMerger.mediaIdentityUrls(info)

        internal fun normalizeMediaUrl(rawUrl: String?) = DetectionCandidateMerger.normalizeMediaUrl(rawUrl)

        /**
         * Decides whether the detected-media list may survive an [onStartPage]
         * event for [url].
         *
         * Only the very first page-start of the tab, when it also happens to be
         * the initial URL, keeps the list (first open, restored state). The first
         * page-start can be a different URL (redirects, restores), so the flag is
         * "any page-start handled" rather than "initial URL seen": once any page
         * has started, reaching the initial URL later must clear the previous
         * page's media — stale entries would otherwise pollute the
         * already-detected check and linger in the panel.
         */
        internal fun shouldKeepDetectedMediaOnPageStart(
            url: String,
            initialUrl: String,
            hasHandledPageStart: Boolean
        ): Boolean = DetectionPageSession.keepOnStart(url, initialUrl, hasHandledPageStart)
    }

    // key: videoInfo.id, value: format - string
    val selectedFormats = ObservableField<Map<String, String>>()

    // key: videoInfo.id, value: title - string
    val formatsTitles = ObservableField<Map<String, String>>()

    val selectedFormatUrl = ObservableField<String>()

    var initialUrl: String = ""

    @Volatile
    var m3u8LoadingList = ObservableField<Set<String>>(emptySet())

    @Volatile
    var regularLoadingList = ObservableField<Set<String>>(emptySet())

    val showDetectedVideosEvent = SingleLiveEvent<Void?>()

    val videoPushedEvent = SingleLiveEvent<Void?>()

    val imageScanRequestedEvent = SingleLiveEvent<Void?>()

    val detectionFeedbackEvent = SingleLiveEvent<String>()

    @Volatile
    var downloadButtonState =
        ObservableField<DownloadButtonState>(DownloadButtonStateCanNotDownload())

    val executorReload = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    var webTabModel: WebTabViewModel? = null
    lateinit var settingsModel: SettingsViewModel
    val detectedVideosList = ObservableField(setOf<VideoInfo>())
    val sortedDetectedVideosList = ObservableField<List<VideoInfo>>(emptyList())
    val sortedDetectedImagesList = ObservableField<List<VideoInfo>>(emptyList())
    val selectedImageIds = ObservableField<Set<String>>(emptySet())
    val hasProtectedMedia = ObservableBoolean(false)
    val detectedPanelTitle = ObservableField<String>()
    val hasTelegramPostPreview = ObservableBoolean(false)
    val hasTelegramDescription = ObservableBoolean(false)
    val hasTelegramThumbnail = ObservableBoolean(false)
    val hasTelegramPosterOnlyMedia = ObservableBoolean(false)
    val telegramPostChannel = ObservableField("")
    val telegramPostDescription = ObservableField("")
    val telegramPostThumbnail = ObservableField("")
    val telegramPostMediaSummary = ObservableField("")
    val telegramPostOpenUrl = ObservableField("")

    private val pageSession = DetectionPageSession()

    @Volatile
    private var telegramVideoOrder: List<String> = emptyList()

    val filterRegex =
        Regex("^(.*\\.(apk|html|xml|ico|css|js|png|gif|json|jpg|jpeg|svg|woff|woff2|m3u8|mpd|ts|php|ttf|otf|eot|cur|webp|bmp|tif|tiff|psd|ai|eps|pdf|doc|docx|xls|xlsx|ppt|pptx|csv|md|rtf|vtt|srt|swf|jar|log|txt|m4s))?$")
    val downloadButtonIcon = ObservableInt(R.drawable.invisible_24px)
    val detectedVideosCount = ObservableInt(0)
    val detectedImagesCount = ObservableInt(0)
    val hasDetectedVideos = ObservableBoolean(false)
    val hasDetectedImages = ObservableBoolean(false)
    val hasDetectedMedia = ObservableBoolean(false)
    val hasSelectedImages = ObservableBoolean(false)
    val selectedImagesCount = ObservableInt(0)
    val detectedVideosBadgeText = ObservableField("")
    val detectedImagesBadgeText = ObservableField("")
    val lastDetectionError = ObservableField<String?>()
    val detectionStatusText = ObservableField("")
    val hasDetectionStatus = ObservableBoolean(false)
    val detectionStatusIsError = ObservableBoolean(false)

    @Volatile
    // Compatibility registry for the independent ServiceWorker detector.
    var verifyVideoLinkJobStorage = com.myAllVideoBrowser.util.DisposableJobRegistry()

    private val verification = DetectionVerificationScheduler(
        scope = viewModelScope,
        schedulers = baseSchedulers,
        repository = videoRepository,
        currentGeneration = ::currentPageGeneration,
        useLegacy = { settingsModel.isUseLegacyM3u8Detection.get() },
        checkAudio = { settingsModel.isCheckOnAudio.get() },
        activeChanged = ::verificationChanged,
        publish = ::publishVerification
    )
    private val manualManifestLoadings = mutableSetOf<String>()
    private val hasCheckLoadingsM3u8 = ObservableBoolean(false)
    private val hasCheckLoadingsRegular = ObservableBoolean(false)

    private val executorRegular = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val imageProbePermits = Semaphore(4)

    @Volatile
    private var lastManualDetectionRequestAt = 0L

    private val regularLoadingListCallback = object : OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            val notEmpty = regularLoadingList.get()?.isNotEmpty() == true
            hasCheckLoadingsRegular.set(notEmpty)
            if (notEmpty) {
                setButtonState(DownloadButtonStateCanNotDownload())
            }
        }
    }

    private val m3u8LoadingListCallback = object : OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            val notEmpty = m3u8LoadingList.get()?.isNotEmpty() == true
            hasCheckLoadingsM3u8.set(notEmpty)
            if (notEmpty) {
                setButtonState(DownloadButtonStateCanNotDownload())
            }
        }
    }

    private val downloadButtonStateCallback = object : OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            runOnMain {
                when (downloadButtonState.get()) {
                    is DownloadButtonStateCanNotDownload -> downloadButtonIcon.set(R.drawable.refresh_24px)
                    is DownloadButtonStateCanDownload -> downloadButtonIcon.set(R.drawable.ic_download_24dp)
                    is DownloadButtonStateLoading -> {
                        downloadButtonIcon.set(R.drawable.invisible_24px)
                    }

                    null -> {
                        downloadButtonIcon.set(R.drawable.refresh_24px)
                    }
                }
            }
        }
    }

    override fun start() {
        AppLogger.d("START")
        if (detectedPanelTitle.get().isNullOrBlank()) {
            setMediaImportContext(false)
        }
        regularLoadingList.addOnPropertyChangedCallback(regularLoadingListCallback)
        m3u8LoadingList.addOnPropertyChangedCallback(m3u8LoadingListCallback)
        downloadButtonState.addOnPropertyChangedCallback(downloadButtonStateCallback)

        downloadButtonStateCallback.onPropertyChanged(null, 0)
    }

    override fun stop() {
        AppLogger.d("STOP")
        regularLoadingList.removeOnPropertyChangedCallback(regularLoadingListCallback)
        m3u8LoadingList.removeOnPropertyChangedCallback(m3u8LoadingListCallback)
        downloadButtonState.removeOnPropertyChangedCallback(downloadButtonStateCallback)
        cancelAllCheckJobs()
    }

    override fun onCleared() {
        verification.cancelAll()
        executorRegular.cancel()
        executorReload.cancel()
        super.onCleared()
    }

    override fun onStartPage(url: String, userAgentString: String) {
        val start = pageSession.start(url, initialUrl)
        if (start == DetectionPageSession.Start.DUPLICATE) return
        setDownloadStateNow(DownloadButtonStateCanNotDownload())
        clearDetectionStatus()
        if (start == DetectionPageSession.Start.NEW) {
            setDetectedVideosNow(emptySet())
            cancelAllCheckJobs()
        }

        val req = getRequestWithHeadersForUrl(
            url, url, userAgentString
        )?.build()

        if (req != null) {
            verifyLinkStatus(
                req,
                pageGeneration = pageSession.generation
            )
        }
    }

    fun beginPageContext(url: String): Long {
        val generation = pageSession.begin(url)
        runOnMain {
            if (pageSession.generation != generation) {
                return@runOnMain
            }
            refreshRegularLoadings()
            refreshManifestLoadings()
            hasProtectedMedia.set(false)
            clearTelegramPostStateNow()
            val videos = detectedVideosList.get().orEmpty().filterNot { it.isImage }.toSet()
            sortedDetectedVideosList.set(sortDetectedVideos(videos))
            clearImageSelectionNow()
        }
        return generation
    }

    fun setMediaImportContext(isMediaImport: Boolean) {
        val context = ContextUtils.getApplicationContext()
        runOnMain {
            detectedPanelTitle.set(
                context.getString(
                    if (isMediaImport) R.string.media_import_panel_title
                    else R.string.detected_videos_title
                )
            )
        }
    }

    fun applyTelegramPostResolution(
        pageGeneration: Long,
        resolution: TelegramPostResolution,
        notifyVideoPushed: Boolean = true
    ) {
        if (pageSession.generation != pageGeneration) return
        runOnMain {
            if (pageSession.generation != pageGeneration) {
                return@runOnMain
            }

            val context = ContextUtils.getApplicationContext()
            val preview = resolution.preview
            telegramPostChannel.set(
                preview.channel.ifBlank {
                    runCatching { URI(preview.postUrl).path.substringBeforeLast('/') }
                        .getOrDefault("")
                        .substringAfterLast('/')
                        .let { channel -> if (channel.isBlank()) "Telegram" else "@$channel" }
                }
            )
            telegramPostDescription.set(preview.description)
            hasTelegramDescription.set(preview.description.isNotBlank())
            telegramPostThumbnail.set(preview.thumbnail)
            hasTelegramThumbnail.set(preview.thumbnail.isNotBlank())
            telegramPostOpenUrl.set(preview.postUrl)
            telegramPostMediaSummary.set(
                context.getString(
                    R.string.telegram_post_media_summary,
                    preview.items.size,
                    preview.playableCount
                )
            )
            hasTelegramPosterOnlyMedia.set(preview.posterOnlyCount > 0)
            hasTelegramPostPreview.set(true)

            var detected = detectedVideosList.get().orEmpty()
            val orderedIds = mutableListOf<String>()
            val resolvedSelections = selectedFormats.get().orEmpty().toMutableMap()
            var lastResolvedVideo: VideoInfo? = null
            resolution.videos.forEach { newInfo ->
                val duplicate = detected.firstOrNull { isVideoInfoDuplicate(it, newInfo) }
                val resolved = if (duplicate == null) {
                    newInfo
                } else {
                    mergeTelegramResolvedVideo(duplicate, newInfo).also {
                        detected = detected - duplicate
                    }
                }
                detected = detected + resolved
                orderedIds += resolved.id
                lastResolvedVideo = resolved
                // 保持用户在本次会话里已选中的那条 format，只把旧 key 迁移成新身份。
                DetectionCandidateMerger.reselectKey(resolved, resolvedSelections[resolved.id])
                    .takeUnless { it == "unknown" }
                    ?.let { resolvedSelections[resolved.id] = it }
            }
            telegramVideoOrder = orderedIds
            selectedFormats.set(resolvedSelections)
            setDetectedVideosNow(detected)

            if (lastResolvedVideo != null) {
                setButtonState(DownloadButtonStateCanDownload(lastResolvedVideo))
                clearDetectionStatus()
                if (notifyVideoPushed) {
                    videoPushedEvent.call()
                }
            } else {
                setButtonState(DownloadButtonStateCanNotDownload())
                setDetectionStatus(
                    context.getString(R.string.telegram_post_poster_only_message),
                    isError = false
                )
            }
        }
    }

    fun markProtectedMedia(pageGeneration: Long) {
        if (!pageSession.markProtected(pageGeneration)) return
        runOnMain {
            if (pageSession.generation != pageGeneration) {
                return@runOnMain
            }
            hasProtectedMedia.set(true)
            if (!hasDetectedVideos.get()) {
                lastDetectionError.set(null)
                detectionStatusText.set("")
                hasDetectionStatus.set(false)
                detectionStatusIsError.set(false)
            }
        }
    }

    fun updatePageMediaMetadata(pageGeneration: Long, metadata: PageMediaMetadata) {
        if (!isCurrentPageGeneration(pageGeneration)) return
        runOnMain {
            if (!pageSession.update(pageGeneration, metadata)) return@runOnMain
            val videos = detectedVideosList.get().orEmpty().filterNot { it.isImage }.toSet()
            sortedDetectedVideosList.set(sortDetectedVideos(videos))
        }
    }

    fun displayDurationMs(videoInfo: VideoInfo): Long {
        return DetectedMediaPresentation.displayDurationMs(videoInfo, pageSession.metadata)
    }

    fun onReloadPage(url: String, userAgentString: String) {
        pageSession.reload(url)
        setDownloadStateNow(DownloadButtonStateCanNotDownload())
        showDetectionNotice(R.string.detection_status_checking)

        setDetectedVideosNow(mutableSetOf())
        cancelAllCheckJobs()

        val req = getRequestWithHeadersForUrl(
            url, url, userAgentString
        )?.build()

        if (req != null) {
            verifyLinkStatus(
                req,
                pageGeneration = pageSession.generation
            )
        }
    }

    override fun hasCheckLoadingsRegular(): ObservableBoolean {
        return hasCheckLoadingsRegular
    }

    override fun hasCheckLoadingsM3u8(): ObservableBoolean {
        return hasCheckLoadingsM3u8
    }

    override fun showVideoInfo() {
        AppLogger.d("SHOW")
        if ((hasProtectedMedia.get() || hasTelegramPostPreview.get()) &&
            !hasDetectedVideos.get()
        ) {
            runOnMain {
                showDetectedVideosEvent.call()
            }
            return
        }
        val state = downloadButtonState.get()

        if (state is DownloadButtonStateCanNotDownload) {
            webTabModel?.getTabTextInput()?.let { url ->
                if (url.startsWith("http")) {
                    lastManualDetectionRequestAt = System.currentTimeMillis()
                    showDetectionNotice(R.string.detection_status_checking)
                    emitDetectionFeedback(detectionStatusText.get().orEmpty())
                    viewModelScope.launch(executorRegular) {
                        onReloadPage(
                            url.trim(),
                            webTabModel?.userAgent?.get() ?: BrowserUserAgent.MOBILE
                        )
                    }
                } else {
                    showDetectionNotice(R.string.detection_no_page_url)
                    emitDetectionFeedback(detectionStatusText.get().orEmpty())
                }
            }
        }

        if (hasDetectedMedia.get()) {
            runOnMain {
                showDetectedVideosEvent.call()
            }
        }
    }

    override fun verifyLinkStatus(
        resourceRequest: Request,
        hlsTitle: String?,
        isM3u8: Boolean,
        isMpd: Boolean,
        pageGeneration: Long?
    ) {
        if (resourceRequest.url.toString().contains("tiktok.")) {
            return
        }

        val eventGeneration = pageGeneration ?: pageSession.generation
        val urlToVerify = resourceRequest.url.toString()
        if (isM3u8 || isMpd) {
            startVerifyProcess(resourceRequest, isM3u8, isMpd, hlsTitle, eventGeneration)
        } else {
            if (urlToVerify.contains(
                    ".txt"
                )
            ) {
                return
            }
            if (settingsModel.getIsFindVideoByUrl().get()) {
                startVerifyProcess(
                    resourceRequest,
                    isM3u8 = false,
                    isMpd = false,
                    pageGeneration = eventGeneration
                )
            }
        }
    }

    open fun startVerifyProcess(
        resourceRequest: Request,
        isM3u8: Boolean,
        isMpd: Boolean,
        hlsTitle: String? = null,
        pageGeneration: Long? = null
    ) {
        verification.submit(VerifyRequestContext(
            resourceRequest, isM3u8, isMpd, hlsTitle, pageGeneration ?: currentPageGeneration()
        ))
    }

    private fun verificationChanged(started: VerifyRequestContext?) {
        runOnMain {
            refreshManifestLoadings()
            if (started != null && verification.owns(started)) {
                showDetectionNotice(R.string.detection_status_checking)
                if (!hasDetectedVideos.get()) {
                    setButtonState(DownloadButtonStateLoading()) { verification.owns(started) }
                }
            }
        }
    }

    private fun publishVerification(context: VerifyRequestContext, result: Result<VideoInfo?>) {
        val error = result.exceptionOrNull()
        val info = result.getOrNull()
        when {
            error != null -> setDetectionError(error, shouldPublish = { verification.owns(context) })
            info != null && info.id.isNotEmpty() -> pushNewVideoInfoToAll(info)
            else -> setButtonState(DownloadButtonStateCanNotDownload()) { verification.owns(context) }
        }
    }

    @Synchronized
    open fun pushNewVideoInfoToAll(newInfo: VideoInfo) {
        if (newInfo.formats.formats.isEmpty()) {
            return
        }

        if (newInfo.id.isEmpty()) {
            return
        }

        if (newInfo.isImage) {
            pushNewImageInfo(newInfo)
            return
        }

        if (shouldSkipShortVideo(newInfo)) {
            AppLogger.d("SKIP SHORT VIDEO INFO: durationMs=${newInfo.duration} ${DetectionCandidateMerger.videoLogSummary(newInfo)}")
            return
        }

        val detectedVideos = detectedVideosList.get() ?: emptySet()

        val duplicate = detectedVideos.firstOrNull { isVideoInfoDuplicate(it, newInfo) }
        if (duplicate != null) {
            val merged = DetectionCandidateMerger.merge(duplicate, newInfo)
            setDetectedVideosNow(detectedVideos - duplicate + merged)
            setButtonState(DownloadButtonStateCanDownload(merged))
            // 合并后立即把旧选择键升级为新身份，但不改变用户实际选中的那条 format。
            reselectAfterMerge(merged)
            AppLogger.d("MERGED DUPLICATED VIDEO INFO: ${DetectionCandidateMerger.videoLogSummary(newInfo)}")
            return
        }

        AppLogger.d(
            "PUSHING ${DetectionCandidateMerger.videoLogSummary(newInfo)} listSize=${detectedVideos.size + 1}"
        )
        setDetectedVideosNow(detectedVideos + newInfo)
        setButtonState(DownloadButtonStateCanDownload(newInfo))
        clearDetectionStatus()
        autoSelectBestFormat(newInfo)

        runOnMain {
            videoPushedEvent.call()
        }
    }

    @Synchronized
    fun pushNewImageInfo(newInfo: VideoInfo) {
        if (!newInfo.isImage || newInfo.id.isBlank() || newInfo.formats.formats.isEmpty()) {
            return
        }

        val detectedMedia = detectedVideosList.get().orEmpty()
        val duplicate = detectedMedia.firstOrNull { existing ->
            existing.isImage && mediaIdentityUrls(existing).intersect(mediaIdentityUrls(newInfo)).isNotEmpty()
        }
        if (duplicate != null) {
            val merged = DetectionCandidateMerger.merge(duplicate, newInfo)
            setDetectedVideosNow(detectedMedia - duplicate + merged)
            reselectAfterMerge(merged)
            return
        }

        setDetectedVideosNow(LinkedHashSet<VideoInfo>(detectedMedia.size + 1).apply {
            addAll(detectedMedia)
            add(newInfo)
        })
        clearDetectionStatus()
    }

    /**
     * WebView image scans cannot see cross-origin response headers. Probe the
     * image with the same restricted browser headers before creating the
     * candidate so extension and MIME metadata match the actual resource.
     *
     * Candidates whose URL identity is already detected, or already being probed
     * for the same page generation by a concurrent scan, are skipped without a
     * network round-trip. Probes are keyed by page generation so an in-flight
     * probe for a stale page never suppresses the same image on the current page.
     */
    fun resolveAndPushImageInfo(
        request: BrowserDownloadRequest,
        fallbackTitle: String?,
        pageGeneration: Long? = null
    ) {
        // Repeated scans of the same page must not re-issue HEAD/Range probes for
        // images that are already in the list. The candidate is deduplicated by
        // the same URL identity pushNewImageInfo() would use, but before the
        // network round-trip.
        if (isImageCandidateAlreadyDetected(request.url)) {
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            if (pageGeneration != null && !isCurrentPageGeneration(pageGeneration)) {
                return@launch
            }
            if (isImageCandidateAlreadyDetected(request.url)) {
                return@launch
            }

            // Claim the probe identity before competing for a permit, so duplicate
            // candidates for the same image never occupy one of the probe permits.
            val probeIdentity = normalizeMediaUrl(request.url)
            if (!pageSession.imageProbes.tryAcquire(pageGeneration, probeIdentity)) {
                return@launch
            }

            try {
                // The coroutines Semaphore suspends waiters instead of blocking a
                // Dispatchers.IO thread, so a large scan cannot park threads while
                // waiting for one of the four probe slots.
                imageProbePermits.withPermit {
                    // The waiter may have been suspended for a while, during which
                    // the page can have navigated; re-check before the round-trip so
                    // stale probes never hit the network.
                    if (pageGeneration != null && !isCurrentPageGeneration(pageGeneration)) {
                        return@withPermit
                    }

                    val resolvedRequest = resolveImageResponseMetadata(request)
                    val imageInfo = resolvedRequest.toDirectMediaVideoInfo(fallbackTitle)
                    if (imageInfo != null &&
                        (pageGeneration == null || isCurrentPageGeneration(pageGeneration))
                    ) {
                        // Publish on the main thread before releasing the probe gate, so
                        // the detected list already contains the image when the next scan
                        // asks whether it still needs to be probed.
                        withContext(Dispatchers.Main.immediate) {
                            if (pageGeneration == null || isCurrentPageGeneration(pageGeneration)) {
                                pushNewImageInfo(imageInfo)
                            }
                        }
                    }
                }
            } finally {
                pageSession.imageProbes.release(pageGeneration, probeIdentity)
            }
        }
    }

    fun currentPageGeneration(): Long = pageSession.generation

    fun isCurrentPageGeneration(pageGeneration: Long): Boolean =
        pageSession.generation == pageGeneration

    @Synchronized
    private fun isImageCandidateAlreadyDetected(url: String): Boolean {
        return isImageAlreadyDetected(detectedVideosList.get().orEmpty(), url)
    }

    private fun resolveImageResponseMetadata(
        request: BrowserDownloadRequest
    ): BrowserDownloadRequest {
        if (!request.isHttpRequest() || request.mediaType() != ContentType.IMAGE) {
            return request
        }

        val headers = request.allowedDownloadHeaders().toHeaders()
        val client = okHttpProxyClient.getProxyOkHttpClient()
        val probeRequests = listOf(
            Request.Builder()
                .url(request.url)
                .headers(headers)
                .head()
                .build(),
            Request.Builder()
                .url(request.url)
                .headers(headers)
                .header("Range", "bytes=0-0")
                .get()
                .build()
        )

        probeRequests.forEach { probeRequest ->
            val resolved = runCatching {
                client.newCall(probeRequest).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@use null
                    }

                    val responseMimeType = response.header("Content-Type")
                    val responseContentDisposition = response.header("Content-Disposition")
                    val candidate = request.withResponseMetadata(
                        responseMimeType = responseMimeType,
                        responseContentDisposition = responseContentDisposition,
                        responseContentLength = response.contentLengthOrUnknown()
                    )
                    val hasAuthoritativeImageMime = responseMimeType
                        ?.substringBefore(';')
                        ?.trim()
                        ?.startsWith("image/", ignoreCase = true) == true
                    val hasImageDisposition = responseContentDisposition
                        ?.let {
                            BrowserMediaClassifier.classify(
                                url = request.url,
                                contentDisposition = it
                            ) == ContentType.IMAGE
                        } == true

                    if (hasAuthoritativeImageMime || hasImageDisposition) candidate else null
                }
            }.getOrNull()
            if (resolved != null) {
                return resolved
            }
        }

        // A few CDNs reject both HEAD and range requests. Keep the original
        // candidate as a last-resort fallback rather than hiding a detected
        // image solely because metadata probing was unavailable.
        return request
    }

    fun requestImageScan() {
        imageScanRequestedEvent.call()
    }

    fun toggleImageSelection(imageInfo: VideoInfo) {
        if (!imageInfo.isImage) return
        runOnMain {
            val current = selectedImageIds.get().orEmpty()
            updateImageSelectionNow(
                if (imageInfo.id in current) current - imageInfo.id else current + imageInfo.id
            )
        }
    }

    fun selectAllImages() {
        runOnMain {
            updateImageSelectionNow(sortedDetectedImagesList.get().orEmpty().map { it.id }.toSet())
        }
    }

    fun clearImageSelection() {
        runOnMain { clearImageSelectionNow() }
    }

    fun isImageSelected(imageId: String): Boolean = imageId in selectedImageIds.get().orEmpty()

    fun selectedImages(): List<VideoInfo> {
        val selected = selectedImageIds.get().orEmpty()
        return sortedDetectedImagesList.get().orEmpty().filter { it.id in selected }
    }

    private fun autoSelectBestFormat(videoInfo: VideoInfo) {
        val current = selectedFormats.get().orEmpty()
        val resolved = DetectionCandidateMerger.reselectKey(videoInfo, current[videoInfo.id]) ?: return
        if (resolved == "unknown") return
        if (current[videoInfo.id] != resolved) {
            selectedFormats.set(current + (videoInfo.id to resolved))
        }
    }

    fun applyThumbnailToDetectedVideos(thumbnailUrl: String) {
        if (thumbnailUrl.isBlank()) {
            return
        }

        val detectedVideos = detectedVideosList.get() ?: return
        val updatedVideos = detectedVideos.map { videoInfo ->
            if (videoInfo.thumbnail.isBlank()) {
                videoInfo.copy(thumbnail = thumbnailUrl)
            } else {
                videoInfo
            }
        }.toSet()

        setDetectedVideosNow(updatedVideos)
    }

    /**
     * 站点适配器（KVS flashvars 等）补出来的清晰度，合并进该页面的播放器候选。
     *
     * 竞态安全（约束 5）：`pageGeneration` 必须是当前页面世代，否则直接丢弃——旧页面的清单
     * 绝不允许混进新页面；页面切换会走 [beginPageContext] 并清掉旧候选，所以“候选已不存在”也一并丢弃。
     *
     * 合并规则（约束 4）：挂到同一条候选下，身份仍然复用 `FormatIdentity`；
     * 适配器清单里与既有格式 **URL 相同** 的条目不新增行，只把 `_text` 标签补到既有行上，
     * 避免同一个清晰度出现两行。
     *
     * @return 是否真的改动了候选列表（幂等：重复调用不会引起界面抖动）。
     */
    @Synchronized
    fun mergeSiteAdapterFormats(
        pageGeneration: Long,
        preferredVideoId: String?,
        formats: List<VideoFormatEntity>
    ): Boolean {
        if (formats.isEmpty()) {
            return false
        }

        val currentGeneration = pageSession.generation
        if (currentGeneration != pageGeneration) {
            AppLogger.d(
                "SITE_ADAPTER: discarded stale generation=$pageGeneration current=$currentGeneration"
            )
            return false
        }

        val candidates = detectedVideosList.get().orEmpty().map {
            SiteAdapterCandidate(videoId = it.id, normalizedUrls = mediaIdentityUrls(it))
        }
        val adapterUrls = formats
            .flatMap { listOfNotNull(it.url, it.manifestUrl) }
            .map { normalizeMediaUrl(it) }
            .filter { it.isNotBlank() }
            .toSet()

        val decision = SiteAdapterAttachmentPolicy.decide(candidates, adapterUrls, preferredVideoId)
        if (decision !is SiteAdapterAttachment.Attach) {
            AppLogger.d(
                "SITE_ADAPTER: skipped decision=$decision candidates=${candidates.size} urls=${adapterUrls.size}"
            )
            return false
        }

        var applied = false
        runOnMain {
            val current = detectedVideosList.get().orEmpty()
            if (!isCurrentPageGeneration(pageGeneration)) return@runOnMain
            val target = current.firstOrNull { it.id == decision.videoId } ?: return@runOnMain
            val existingFormats = target.formats.formats

            val mergeResult = SiteAdapterFormatMerge.merge(
                existing = existingFormats,
                incoming = formats,
                urlIdentity = ::normalizeMediaUrl,
                identityOf = { format -> VideoFormatUi.selectionKey(target, format) }
            )
            if (!mergeResult.changed) {
                return@runOnMain
            }

            val result = DetectionCandidateMerger.merge(
                target,
                target.copy(formats = VideFormatEntityList(mergeResult.formats))
            )
            val beforeIds = existingFormats.map { VideoFormatUi.selectionKey(target, it) }.toSet()
            val afterIds = result.formats.formats.map { VideoFormatUi.selectionKey(result, it) }.toSet()

            setDetectedVideosNow(current - target + result)
            setButtonState(DownloadButtonStateCanDownload(result))
            // 合并后把旧的选中键升级为新身份，但不改变用户实际选中的那条 format。
            reselectAfterMerge(result)
            applied = true
            AppLogger.d(
                "SITE_ADAPTER: attached video=${target.id} overlap=${decision.overlap} " +
                    "added=${mergeResult.addedCount} labels=${mergeResult.labelUpdateCount} " +
                    "qualities=${beforeIds.size}->${afterIds.size} total=${result.formats.formats.size}"
            )
        }
        return applied
    }

    protected fun isVideoInfoDuplicate(existing: VideoInfo, newInfo: VideoInfo): Boolean =
        DetectionCandidateMerger.isVideoInfoDuplicate(existing, newInfo)

    /** 合并/刷新后统一入口：把该视频的选中值迁移到新身份（无选中时不启发式选中）。 */
    private fun reselectAfterMerge(info: VideoInfo) {
        runOnMain {
            val current = selectedFormats.get().orEmpty()
            val oldKey = current[info.id] ?: return@runOnMain
            val migrated = DetectionCandidateMerger.reselectKey(info, oldKey) ?: return@runOnMain
            if (migrated != oldKey && migrated != "unknown") {
                selectedFormats.set(current + (info.id to migrated))
            }
        }
    }

    protected fun shouldSkipShortVideo(info: VideoInfo): Boolean {
        if (!settingsModel.isFilterShortVideos.get() || info.isLive) {
            return false
        }

        val duration = DetectionCandidateMerger.detectedDurationMs(info)
        val minimumDurationMs =
            (settingsModel.shortVideoFilterDurationSeconds.get().coerceIn(5, 120)) * 1_000L
        return duration in 1 until minimumDurationMs
    }

    override fun getDownloadBtnIcon(): ObservableInt {
        return downloadButtonIcon
    }

    override fun checkRegularVideoOrAudio(
        request: Request?, isCheckOnAudio: Boolean, isCheckOnVideo: Boolean
    ): Disposable? {
        if (request == null) {
            return null
        }

        val uriString = request.url.toString()

        if (!uriString.startsWith("http")) {
            return null
        }

        val clearedUrl = uriString.split("?").first().trim()

        if (clearedUrl.contains(filterRegex)) {
            return null
        }

        val headers = try {
            request.headers.toMap().toMutableMap()
        } catch (_: Throwable) {
            mutableMapOf()
        }

        val check = pageSession.regular(uriString)
        val pageUrl = webTabModel?.getTabTextInput()
        val current = { pageSession.accepts(check) }
        refreshRegularLoadings()
        val disposable = io.reactivex.rxjava3.core.Observable.create<Unit> {
            val emitter = it
            if (current() && !emitter.isDisposed) {
                if (uriString.contains(".mp4")) {
                    setButtonState(DownloadButtonStateLoading(), current)
                }
                propagateCheckJob(
                    uriString, headers, isCheckOnAudio, isCheckOnVideo, pageUrl,
                    shouldPublish = { current() && !emitter.isDisposed },
                    onVideoDetected = { info ->
                        runOnMain { if (current()) pushNewVideoInfoToAll(info) }
                    }
                )
            }
            emitter.onComplete()
        }.doOnError { e ->
            AppLogger.e("Detection: regularCheck failed mediaHost=${request.url.host} error=${DiagnosticLogRedaction.errorType(e)}")
            setDetectionError(e, shouldPublish = current)
        }.onErrorComplete().subscribeOn(baseSchedulers.io).doFinally {
            pageSession.finish(check)
            refreshRegularLoadings()
        }.subscribe()

        return disposable
    }

    override fun cancelAllCheckJobs() {
        verification.cancelAll()
        verifyVideoLinkJobStorage.cancelAll()
        pageSession.invalidateChecks()
        runOnMain {
            refreshRegularLoadings()
            manualManifestLoadings.clear()
            refreshManifestLoadings()
        }
    }

    private fun setDownloadStateNow(state: DownloadButtonState) {
        runOnMain {
            downloadButtonState.set(state)
        }
    }

    private fun setDetectedVideosNow(videos: Set<VideoInfo>) {
        runOnMain {
            val images = videos.filter { it.isImage }
            val playableVideos = videos.filterNot { it.isImage }.toSet()
            detectedVideosList.set(videos)
            sortedDetectedVideosList.set(sortDetectedVideos(playableVideos))
            sortedDetectedImagesList.set(images)
            detectedVideosCount.set(playableVideos.size)
            detectedImagesCount.set(images.size)
            hasDetectedVideos.set(playableVideos.isNotEmpty())
            hasDetectedImages.set(images.isNotEmpty())
            hasDetectedMedia.set(videos.isNotEmpty())
            detectedVideosBadgeText.set(
                when {
                    playableVideos.isEmpty() -> ""
                    playableVideos.size > 99 -> "99+"
                    else -> playableVideos.size.toString()
                }
            )
            detectedImagesBadgeText.set(
                when {
                    images.isEmpty() -> ""
                    images.size > 99 -> "99+"
                    else -> images.size.toString()
                }
            )
            updateImageSelectionNow(
                selectedImageIds.get().orEmpty().intersect(images.map { it.id }.toSet())
            )
            if (videos.isNotEmpty()) {
                lastDetectionError.set(null)
                detectionStatusText.set("")
                hasDetectionStatus.set(false)
                detectionStatusIsError.set(false)
            }
        }
    }

    private fun updateImageSelectionNow(ids: Set<String>) {
        selectedImageIds.set(ids)
        selectedImagesCount.set(ids.size)
        hasSelectedImages.set(ids.isNotEmpty())
    }

    private fun clearImageSelectionNow() {
        updateImageSelectionNow(emptySet())
    }

    private fun sortDetectedVideos(videos: Set<VideoInfo>): List<VideoInfo> {
        val sorted = DetectedMediaPresentation.sort(videos.toList(), pageSession.metadata)
        if (telegramVideoOrder.isEmpty()) return sorted

        val telegramRank = telegramVideoOrder.withIndex().associate { it.value to it.index }
        val fallbackRank = sorted.withIndex().associate { it.value.id to it.index }
        return sorted.sortedWith(
            compareBy<VideoInfo> { telegramRank[it.id] ?: Int.MAX_VALUE }
                .thenBy { fallbackRank[it.id] ?: Int.MAX_VALUE }
        )
    }

    private fun clearTelegramPostStateNow() {
        telegramVideoOrder = emptyList()
        hasTelegramPostPreview.set(false)
        hasTelegramDescription.set(false)
        hasTelegramThumbnail.set(false)
        hasTelegramPosterOnlyMedia.set(false)
        telegramPostChannel.set("")
        telegramPostDescription.set("")
        telegramPostThumbnail.set("")
        telegramPostMediaSummary.set("")
        telegramPostOpenUrl.set("")
    }

    private fun refreshRegularLoadings() {
        runOnMain {
            regularLoadingList.set(pageSession.loadingUrls())
            updateDetectionStatusAfterLoadingChange()
        }
    }

    fun updateM3u8Loading(url: String, isLoading: Boolean) {
        runOnMain {
            if (isLoading) manualManifestLoadings.add(url) else manualManifestLoadings.remove(url)
            refreshManifestLoadings()
        }
    }

    private fun refreshManifestLoadings() {
        // Read when this main-thread callback executes, never publish a captured old set.
        m3u8LoadingList.set(manualManifestLoadings + verification.loadingUrls())
        updateDetectionStatusAfterLoadingChange()
    }

    fun showDetectionNotice(@StringRes messageRes: Int) {
        if (hasDetectedMedia.get()) {
            clearDetectionStatus()
            return
        }
        val context = ContextUtils.getApplicationContext()
        setDetectionStatus(context.getString(messageRes), isError = false)
    }

    fun showDetectionError(error: Throwable) {
        setDetectionError(error, forceVisible = true)
    }

    fun clearDetectionStatus(shouldPublish: () -> Boolean = { true }) {
        runOnMain {
            if (!shouldPublish()) {
                return@runOnMain
            }
            lastDetectionError.set(null)
            detectionStatusText.set("")
            hasDetectionStatus.set(false)
            detectionStatusIsError.set(false)
        }
    }

    protected fun setDetectionError(
        error: Throwable,
        forceVisible: Boolean = false,
        shouldPublish: () -> Boolean = { true }
    ) {
        if (!shouldPublish()) {
            return
        }
        if (hasDetectedMedia.get()) {
            clearDetectionStatus(shouldPublish)
            return
        }
        if (!forceVisible && !shouldShowManualDetectionError()) {
            return
        }

        val context = ContextUtils.getApplicationContext()
        val message = UserFacingError.detectionMessage(context, error)
        setDetectionStatus(message, isError = true, shouldPublish = shouldPublish)
        if (!forceVisible) {
            emitDetectionFeedback(message, shouldPublish)
        }
    }

    private fun setDetectionStatus(
        message: String,
        isError: Boolean,
        shouldPublish: () -> Boolean = { true }
    ) {
        runOnMain {
            if (!shouldPublish()) {
                return@runOnMain
            }
            if (hasDetectedMedia.get()) {
                lastDetectionError.set(null)
                detectionStatusText.set("")
                hasDetectionStatus.set(false)
                detectionStatusIsError.set(false)
                return@runOnMain
            }
            if (isError) {
                lastDetectionError.set(message)
            } else {
                lastDetectionError.set(null)
            }
            detectionStatusText.set(message)
            hasDetectionStatus.set(message.isNotBlank())
            detectionStatusIsError.set(isError)
        }
    }

    private fun emitDetectionFeedback(
        message: String,
        shouldPublish: () -> Boolean = { true }
    ) {
        if (message.isBlank()) {
            return
        }

        runOnMain {
            if (!shouldPublish()) {
                return@runOnMain
            }
            detectionFeedbackEvent.value = message
        }
    }

    private fun shouldShowManualDetectionError(): Boolean {
        return System.currentTimeMillis() - lastManualDetectionRequestAt < 15_000L &&
            !hasDetectedMedia.get()
    }

    private fun updateDetectionStatusAfterLoadingChange() {
        if (hasDetectedMedia.get()) {
            clearDetectionStatus()
            return
        }
        if (detectionStatusIsError.get()) {
            return
        }

        val hasLoading = regularLoadingList.get()?.isNotEmpty() == true ||
            m3u8LoadingList.get()?.isNotEmpty() == true
        val context = ContextUtils.getApplicationContext()
        val checking = context.getString(R.string.detection_status_checking)
        when {
            hasLoading -> setDetectionStatus(checking, isError = false)
            detectionStatusText.get() == checking -> {
                setDetectionStatus(context.getString(R.string.detection_status_empty), isError = false)
            }
        }
    }

    @Synchronized
    fun setButtonState(
        state: DownloadButtonState,
        shouldPublish: () -> Boolean = { true }
    ) {
        runOnMain {
            if (!shouldPublish()) {
                return@runOnMain
            }
            when (state) {
                is DownloadButtonStateCanDownload -> {
                    downloadButtonState.set(state)
                }

                is DownloadButtonStateCanNotDownload -> {
                    val videos = sortedDetectedVideosList.get().orEmpty()
                    if (videos.isEmpty()) {
                        downloadButtonState.set(DownloadButtonStateCanNotDownload())
                    } else {
                        downloadButtonState.set(
                            DownloadButtonStateCanDownload(
                                videos.first()
                            )
                        )
                    }
                }

                is DownloadButtonStateLoading -> {
                    val list = sortedDetectedVideosList.get().orEmpty()
                    if (list.isEmpty()) {
                        downloadButtonState.set(DownloadButtonStateLoading())
                    } else {
                        downloadButtonState.set(DownloadButtonStateCanDownload(list.first()))
                    }
                }
            }
        }
    }

    private fun getRequestWithHeadersForUrl(
        url: String,
        originalUrl: String,
        userAgent: String,
        alternativeHeaders: Map<String, String> = emptyMap()
    ): Request.Builder? {
        try {
            val cookies = try {
                CookieManager.getInstance().getCookie(url) ?: ""
            } catch (_: Throwable) {
                ""
            }
            val stringBuilder = StringBuilder()
            if (cookies.isNotEmpty()) {
                for (cookie in cookies.split(";")) {
                    val parsedCookies = HttpCookie.parse(cookie)

                    for (httpCookie in parsedCookies) {
                        stringBuilder.append("${httpCookie.name}=${httpCookie.value};")
                    }
                }
            }

            if (alternativeHeaders.isEmpty()) {
                val builder = try {
                    Request.Builder().url(url.trim())
                } catch (_: Exception) {
                    null
                }
                originalUrl.toHttpUrlOrNull()?.let { referer ->
                    builder?.addHeader("Referer", referer.toString())
                }

                builder?.addHeader("User-Agent", userAgent)

                try {
                    if (cookies.isNotEmpty()) {
                        builder?.addHeader("Cookie", stringBuilder.toString())
                    }
                } catch (e: Exception) {
                    AppLogger.d("Url parse error error=${e.javaClass.simpleName}")
                }
                return builder

            } else {
                val builder = try {
                    Request.Builder().url(url.trim())
                } catch (_: Exception) {
                    null
                }
                val sanitizedHeaders = alternativeHeaders.toHeaders().newBuilder()
                    .removeAll("Cookie")
                    .build()
                builder?.headers(sanitizedHeaders)
                if (cookies.isNotEmpty()) {
                    builder?.addHeader("Cookie", stringBuilder.toString())
                }

                return builder
            }
        } catch (e: Throwable) {
            AppLogger.e("Detection: buildRequest failed mediaHost=${url.toHttpUrlOrNull()?.host ?: "unknown"} error=${DiagnosticLogRedaction.errorType(e)}")
        }

        return null
    }

    fun propagateCheckJob(
        url: String,
        headersMap: Map<String, String>,
        isCheckOnAudio: Boolean,
        isCheckOnVideo: Boolean,
        pageUrl: String? = webTabModel?.getTabTextInput(),
        shouldPublish: () -> Boolean = { true },
        onVideoDetected: (VideoInfo) -> Unit = { pushNewVideoInfoToAll(it) }
    ) {
        if (!shouldPublish()) {
            return
        }
        val threshold = settingsModel.videoDetectionThreshold.get()

        val initialUrl = url.toHttpUrlOrNull()?.toUrl() ?: return
        val finalUrlPair = runCatching {
            CookieUtils.getFinalRedirectURL(
                initialUrl,
                headersMap,
                okHttpProxyClient.getProxyOkHttpClient()
            )
        }.getOrNull() ?: return
        if (!shouldPublish()) {
            return
        }
        val finalHeaders = finalUrlPair.second.toMap()

        runCatching {
            val request =
                Request.Builder().url(finalUrlPair.first).headers(finalHeaders.toHeaders()).build()

            okHttpProxyClient.getProxyOkHttpClient().newCall(request).execute().use { response ->
                val contentType = response.header("Content-Type").orEmpty()
                val mediaType = BrowserMediaClassifier.classify(
                    url = response.request.url.toString(),
                    contentType = contentType,
                    contentDisposition = response.header("Content-Disposition").orEmpty()
                )
                val contentLength = response.contentLengthOrUnknown()
                    .takeIf { it > 0 }
                    ?: probeContentLength(finalUrlPair.first, finalHeaders)

                if (response.code == 403 || response.code == 401) {
                    handleUnauthorizedResponse(
                        url,
                        pageUrl,
                        threshold,
                        isCheckOnAudio,
                        isCheckOnVideo,
                        shouldPublish,
                        onVideoDetected
                    )
                    return
                }

                val isRegularStreamDetectionOn = settingsModel.isForceStreamDetection.get()

                val isVideo = mediaType == ContentType.VIDEO
                val isAudio = mediaType == ContentType.AUDIO

                val siteRule = SiteDetectionRules.forUrl(url)
                val isLargeEnoughForSiteRule = siteRule?.minimumContentLength
                    ?.takeIf { it > 0L }
                    ?.let { contentLength > it }
                    ?: false
                val isAboveUserThreshold = contentLength > threshold
                val isStreamDetectionOn = isRegularStreamDetectionOn

                val isVideoContent =
                    isVideo && isCheckOnVideo && (isAboveUserThreshold || isLargeEnoughForSiteRule || isStreamDetectionOn)

                val isAudioContent = isAudio && isCheckOnAudio

                if (!shouldPublish()) {
                    return
                }
                if (isVideoContent) {
                    setMediaInfoWrapperFromUrl(
                        finalUrlPair.first,
                        pageUrl,
                        finalHeaders,
                        contentLength,
                        shouldPublish = shouldPublish,
                        onVideoDetected = onVideoDetected
                    )
                } else if (isAudioContent) {
                    setMediaInfoWrapperFromUrl(
                        finalUrlPair.first,
                        pageUrl,
                        finalHeaders,
                        contentLength,
                        isAudio = true,
                        shouldPublish = shouldPublish,
                        onVideoDetected = onVideoDetected
                    )
                }
            }
        }.onFailure { e ->
            AppLogger.e("Detection: propagateCheck failed mediaHost=${url.toHttpUrlOrNull()?.host ?: "unknown"} error=${DiagnosticLogRedaction.errorType(e)}")
            setDetectionError(e, shouldPublish = shouldPublish)
        }
    }

    private fun handleUnauthorizedResponse(
        url: String,
        pageUrl: String?,
        threshold: Int,
        isCheckOnAudio: Boolean,
        isCheckOnVideo: Boolean,
        shouldPublish: () -> Boolean,
        onVideoDetected: (VideoInfo) -> Unit
    ) {
        if (!shouldPublish()) {
            return
        }
        val initialUrl = url.toHttpUrlOrNull()?.toUrl() ?: return
        val finalUrlPairEmpty = runCatching {
            CookieUtils.getFinalRedirectURL(
                initialUrl,
                emptyMap(),
                okHttpProxyClient.getProxyOkHttpClient()
            )
        }.getOrNull() ?: return
        if (!shouldPublish()) {
            return
        }
        val finalHeaders = finalUrlPairEmpty.second.toMap()

        runCatching {
            val request = Request.Builder()
                .url(finalUrlPairEmpty.first)
                .headers(finalHeaders.toHeaders())
                .build()
            okHttpProxyClient.getProxyOkHttpClient().newCall(request).execute().use { response ->
                val contentType = response.header("Content-Type").orEmpty()
                val mediaType = BrowserMediaClassifier.classify(
                    url = response.request.url.toString(),
                    contentType = contentType,
                    contentDisposition = response.header("Content-Disposition").orEmpty()
                )
                val contentLength = response.contentLengthOrUnknown()
                    .takeIf { it > 0 }
                    ?: probeContentLength(finalUrlPairEmpty.first, finalHeaders)

                if (!shouldPublish()) {
                    return
                }
                when {
                    mediaType == ContentType.VIDEO &&
                        isCheckOnVideo && contentLength > threshold.toLong() -> {
                        setMediaInfoWrapperFromUrl(
                            finalUrlPairEmpty.first,
                            pageUrl,
                            finalHeaders,
                            contentLength,
                            shouldPublish = shouldPublish,
                            onVideoDetected = onVideoDetected
                        )
                    }

                    mediaType == ContentType.AUDIO && isCheckOnAudio -> {
                        setMediaInfoWrapperFromUrl(
                            finalUrlPairEmpty.first,
                            pageUrl,
                            finalHeaders,
                            contentLength,
                            isAudio = true,
                            shouldPublish = shouldPublish,
                            onVideoDetected = onVideoDetected
                        )
                    }
                }
            }
        }.onFailure { error ->
            AppLogger.e("Detection: unauthorized retry failed mediaHost=${url.toHttpUrlOrNull()?.host ?: "unknown"} error=${DiagnosticLogRedaction.errorType(error)}")
            setDetectionError(error, shouldPublish = shouldPublish)
        }
    }

    /**
     * Android WebView 已把该请求判定为下载时，不再额外 GET 整个媒体文件。
     * 流清单继续交给既有解析器；普通音视频直接生成现有候选模型。
     */
    fun handleBrowserDownloadRequest(
        downloadRequest: BrowserDownloadRequest,
        pageGeneration: Long? = null
    ) {
        if (pageGeneration != null && !isCurrentPageGeneration(pageGeneration)) return
        val mediaType = downloadRequest.mediaType()
        if (mediaType == ContentType.OTHER) return

        val mediaUrl = downloadRequest.url.toHttpUrlOrNull()?.toUrl() ?: return
        if (mediaType == ContentType.M3U8 || mediaType == ContentType.MPD) {
            val request = runCatching {
                Request.Builder()
                    .url(mediaUrl)
                    .headers(downloadRequest.allowedDownloadHeaders().toHeaders())
                    .build()
            }.getOrNull() ?: return
            verifyLinkStatus(
                request,
                downloadRequest.suggestedTitle(),
                mediaType == ContentType.M3U8,
                mediaType == ContentType.MPD,
                pageGeneration
            )
            return
        }

        downloadRequest.toDirectMediaVideoInfo(webTabModel?.currentTitle?.get())
            ?.let(::pushNewVideoInfoToAll)
    }

    private fun setMediaInfoWrapperFromUrl(
        url: URL,
        originalUrl: String?,
        alternativeHeaders: Map<String, String> = emptyMap(),
        contentLength: Long,
        isAudio: Boolean = false,
        titleOverride: String? = null,
        extensionOverride: String? = null,
        shouldPublish: () -> Boolean = { true },
        onVideoDetected: (VideoInfo) -> Unit = { pushNewVideoInfoToAll(it) }
    ) {
        try {
            if (!url.toString().startsWith("http") || !shouldPublish()) {
                return
            }
            val urlString = url.toString()
            val sourcePageUrl = originalUrl
                ?.trim()
                ?.takeIf { it.toHttpUrlOrNull() != null }
            val inferredHeight = inferHeightFromUrl(urlString)
            val inferredWidth = inferWidthFromUrl(urlString)
            val normalizedContentLength = contentLength.takeIf { it > 0 } ?: 0L
            val qualityLabel = inferredHeight.takeIf { it > 0 }?.let { "${it}p" }
            val mediaExtension = extensionOverride?.takeIf { it.isNotBlank() }
                ?: if (isAudio) "mp3" else "mp4"

            val requestData = Request.Builder()
                .url(urlString)
                .headers(alternativeHeaders.toHeaders())
                .build()
                .toDownloadRequestData()

            val downloadUrls = listOf(requestData)

            val video = VideoInfoWrapper(
                VideoInfo(
                    downloadUrls = downloadUrls,
                    title = titleOverride?.takeIf { it.isNotBlank() }
                        ?: webTabModel?.currentTitle?.get()?.takeIf { it.isNotBlank() }
                        ?: sourcePageUrl?.toHttpUrlOrNull()?.host
                        ?: url.host.takeIf { it.isNotBlank() }
                        ?: "no_title",
                    ext = mediaExtension,
                    originalUrl = sourcePageUrl ?: urlString,
                    // TODO format regular file link
                    formats = VideFormatEntityList(
                        mutableListOf(
                            VideoFormatEntity(
                                formatId = "0",
                                format = if (isAudio) "audio" else qualityLabel
                                    ?: ContextUtils.getApplicationContext()
                                    .getString(R.string.player_resolution),
                                formatNote = qualityLabel,
                                ext = mediaExtension,
                                url = requestData.url,
                                httpHeaders = requestData.headers,
                                width = inferredWidth,
                                height = inferredHeight,
                                fileSize = normalizedContentLength,
                                // 盖章：WebView 探针拿到的直链，已知可下载。
                                downloadStrategy = DownloadStrategy.DIRECT_HTTP.name,
                                sourcePageUrl = sourcePageUrl
                            )
                        )
                    ),
                    isRegularDownload = true
                )
            )
            video.videoInfo?.takeIf { shouldPublish() }?.let(onVideoDetected)
        } catch (e: Throwable) {
            AppLogger.e("Detection: setMediaInfo failed error=${DiagnosticLogRedaction.errorType(e)}")
            setDetectionError(e, shouldPublish = shouldPublish)
        }
    }

    private fun probeContentLength(url: URL, headersMap: Map<String, String>): Long {
        val headers = headersMap.toHeaders()

        runCatching {
            val headRequest = Request.Builder()
                .url(url)
                .headers(headers)
                .head()
                .build()
            okHttpProxyClient.getProxyOkHttpClient().newCall(headRequest).execute().use { response ->
                response.contentLengthOrUnknown().takeIf { it > 0 }?.let {
                    return it
                }
            }
        }

        return runCatching {
            val rangeRequest = Request.Builder()
                .url(url)
                .headers(headers)
                .header("Range", "bytes=0-0")
                .build()
            okHttpProxyClient.getProxyOkHttpClient().newCall(rangeRequest).execute().use { response ->
                response.contentLengthOrUnknown()
            }
        }.getOrDefault(0L)
    }

    private fun inferHeightFromUrl(url: String): Int {
        Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(url)?.let {
            return it.groupValues[1].toIntOrNull() ?: 0
        }

        Regex("""\d{3,5}x(\d{3,5})""").find(url)?.let {
            return it.groupValues[1].toIntOrNull() ?: 0
        }

        return 0
    }

    private fun inferWidthFromUrl(url: String): Int {
        Regex("""(\d{3,5})x\d{3,5}""").find(url)?.let {
            return it.groupValues[1].toIntOrNull() ?: 0
        }

        return 0
    }
}
