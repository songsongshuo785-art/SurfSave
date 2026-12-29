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
import com.myAllVideoBrowser.util.DiagnosticLogRedaction
import com.myAllVideoBrowser.util.ContextUtils
import com.myAllVideoBrowser.util.CookieUtils
import com.myAllVideoBrowser.util.SingleLiveEvent
import com.myAllVideoBrowser.util.UserFacingError
import com.myAllVideoBrowser.util.VideoFormatUi
import com.myAllVideoBrowser.util.media.BrowserMediaClassifier
import com.myAllVideoBrowser.util.media.ContentType
import com.myAllVideoBrowser.util.media.DownloadStrategy
import com.myAllVideoBrowser.util.contentLengthOrUnknown
import com.myAllVideoBrowser.util.media.MediaUrlIdentity
import com.myAllVideoBrowser.util.network.BrowserUserAgent
import com.myAllVideoBrowser.util.telegram.TelegramPostResolution
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import com.myAllVideoBrowser.util.scheduler.BaseSchedulers
import com.myAllVideoBrowser.util.site_adapters.SiteAdapterAttachment
import com.myAllVideoBrowser.util.site_adapters.SiteAdapterAttachmentPolicy
import com.myAllVideoBrowser.util.site_adapters.SiteAdapterCandidate
import com.myAllVideoBrowser.util.site_adapters.SiteAdapterFormatMerge
import io.reactivex.rxjava3.disposables.Disposable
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
import java.net.HttpCookie
import java.net.URI
import java.net.URL
import java.util.LinkedHashSet
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlin.math.abs

open class VideoDetectionTabViewModel @Inject constructor(
    private val videoRepository: VideoRepository,
    private val baseSchedulers: BaseSchedulers,
    private val okHttpProxyClient: OkHttpProxyClient,
) : BaseViewModel(), IVideoDetector {
    companion object {
        internal fun mergeTelegramResolvedVideo(
            existing: VideoInfo,
            resolved: VideoInfo
        ): VideoInfo {
            return resolved.copy(
                id = existing.id,
                thumbnail = resolved.thumbnail.ifBlank { existing.thumbnail },
                duration = maxOf(existing.duration, resolved.duration)
            )
        }

        /**
         * True when an image candidate with the same URL identity is already known.
         * Used to skip the HEAD/Range probe on repeated scans of the same page.
         */
        internal fun isImageAlreadyDetected(existing: Collection<VideoInfo>, url: String): Boolean {
            val identity = normalizeMediaUrl(url)
            if (identity.isBlank()) return false

            return existing.any { info ->
                info.isImage && identity in mediaIdentityUrls(info)
            }
        }

        internal fun mediaIdentityUrls(info: VideoInfo): Set<String> {
            val formatUrls = info.formats.formats.flatMap {
                listOfNotNull(it.url, it.manifestUrl, it.videoOnlyUrl, it.audioOnlyUrl)
            }
            val downloadUrls = info.downloadUrls.map { it.url }
            return (formatUrls + downloadUrls)
                .map { normalizeMediaUrl(it) }
                .filter { it.isNotBlank() }
                .toSet()
        }

        internal fun normalizeMediaUrl(rawUrl: String?): String = MediaUrlIdentity.of(rawUrl)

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
        ): Boolean = !hasHandledPageStart && url == initialUrl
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

    private val protectedMediaPageTracker = ProtectedMediaPageTracker()

    @Volatile
    private var telegramVideoOrder: List<String> = emptyList()

    @Volatile
    private var pageMediaMetadata = PageMediaMetadata()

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
    var verifyVideoLinkJobStorage = com.myAllVideoBrowser.util.DisposableJobRegistry()

    private data class VerifyRequestContext(
        val request: Request,
        val isM3u8: Boolean,
        val isMpd: Boolean,
        val hlsTitle: String?,
        val pageGeneration: Long,
        val runId: Long = 0L
    )

    private data class VerifyOutcome(
        val info: VideoInfo?,
        val error: Throwable?
    )

    private data class VerifyLoadingOwner(
        val taskUrl: String,
        val pageGeneration: Long,
        val runId: Long
    )

    private val verifyContextLock = Any()
    private val verifyRunOwnership = VerifyRunOwnership()
    private val activeVerifyContexts = mutableMapOf<String, VerifyRequestContext>()
    private val pendingVerifyUpgrades = mutableMapOf<String, VerifyRequestContext>()
    private val verifyLoadingLock = Any()
    private val verifyLoadingOwners = mutableMapOf<String, VerifyLoadingOwner>()
    private val hasCheckLoadingsM3u8 = ObservableBoolean(false)
    private val hasCheckLoadingsRegular = ObservableBoolean(false)

    private val executorRegular = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val imageProbePermits = Semaphore(4)
    private val imageProbeGate = ImageProbeGate()

    @Volatile
    private var lastUrl = ""

    /** Set after the first handled onStartPage event, whatever URL it was for. */
    private var hasHandledPageStart = false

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
        executorRegular.cancel()
        executorReload.cancel()
        super.onCleared()
    }

    override fun onStartPage(url: String, userAgentString: String) {
        if (url == lastUrl) {
            AppLogger.d("onStartPage: URL is the same. Not clearing list.")
            return
        }
        lastUrl = url
        setDownloadStateNow(DownloadButtonStateCanNotDownload())
        clearDetectionStatus()

        val keepDetectedMedia =
            shouldKeepDetectedMediaOnPageStart(url, initialUrl, hasHandledPageStart)
        hasHandledPageStart = true
        if (keepDetectedMedia) {
            AppLogger.d("onStartPage: first load of the initial url. Skipped clearing list.")
        } else {
            AppLogger.d("onStartPage: clearing list for the new page.")
            setDetectedVideosNow(mutableSetOf())
            cancelAllCheckJobs()
        }

        val req = getRequestWithHeadersForUrl(
            url, url, userAgentString
        )?.build()

        if (req != null) {
            verifyLinkStatus(
                req,
                pageGeneration = protectedMediaPageTracker.snapshot().generation
            )
        }
    }

    fun beginPageContext(url: String): Long {
        val snapshot = protectedMediaPageTracker.beginPage(url)
        runOnMain {
            if (protectedMediaPageTracker.snapshot().generation != snapshot.generation) {
                return@runOnMain
            }
            pageMediaMetadata = PageMediaMetadata(pageUrl = url)
            hasProtectedMedia.set(false)
            clearTelegramPostStateNow()
            val videos = detectedVideosList.get().orEmpty().filterNot { it.isImage }.toSet()
            sortedDetectedVideosList.set(sortDetectedVideos(videos))
            clearImageSelectionNow()
        }
        return snapshot.generation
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
        if (protectedMediaPageTracker.snapshot().generation != pageGeneration) return
        runOnMain {
            if (protectedMediaPageTracker.snapshot().generation != pageGeneration) {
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
                reselectKey(resolved, resolvedSelections[resolved.id])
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
        val snapshot = protectedMediaPageTracker.markProtectedMedia(pageGeneration) ?: return
        runOnMain {
            if (protectedMediaPageTracker.snapshot().generation != snapshot.generation) {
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
        if (protectedMediaPageTracker.snapshot().generation != pageGeneration) return
        runOnMain {
            if (protectedMediaPageTracker.snapshot().generation != pageGeneration) {
                return@runOnMain
            }
            pageMediaMetadata = metadata
            val videos = detectedVideosList.get().orEmpty().filterNot { it.isImage }.toSet()
            sortedDetectedVideosList.set(sortDetectedVideos(videos))
        }
    }

    fun displayDurationMs(videoInfo: VideoInfo): Long {
        return DetectedMediaPresentation.displayDurationMs(videoInfo, pageMediaMetadata)
    }

    fun onReloadPage(url: String, userAgentString: String) {
        lastUrl = url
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
                pageGeneration = protectedMediaPageTracker.snapshot().generation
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

        val eventGeneration = pageGeneration ?: protectedMediaPageTracker.snapshot().generation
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
        val taskUrl = resourceRequest.url.toString().trim()
        if (taskUrl.isEmpty()) return

        val mediaHost = resourceRequest.url.host
        val eventGeneration = pageGeneration ?: protectedMediaPageTracker.snapshot().generation
        if (!isCurrentPageGeneration(eventGeneration)) {
            AppLogger.d(
                "DETECTION_TASK: stale_event_dropped mediaHost=$mediaHost " +
                    "generation=$eventGeneration current=${protectedMediaPageTracker.snapshot().generation}"
            )
            return
        }

        when (val claim = verifyRunOwnership.claim(taskUrl, eventGeneration)) {
            is VerifyRunOwnership.ClaimResult.Stale -> {
                AppLogger.d(
                    "DETECTION_TASK: stale_generation_drop mediaHost=$mediaHost " +
                        "generation=$eventGeneration activeGeneration=${claim.activePageGeneration} " +
                        "activeRunId=${claim.activeRunId}"
                )
                return
            }

            is VerifyRunOwnership.ClaimResult.Duplicate -> {
                // 同一页面代次内同一 URL 的验证已在执行：仅当后到请求可以整组替换当前
                // 上下文时记录一次升级，在当前任务结束后重验；等价、降级或冲突的重复上报忽略。
                val incomingContext = VerifyRequestContext(
                    request = resourceRequest,
                    isM3u8 = isM3u8,
                    isMpd = isMpd,
                    hlsTitle = hlsTitle,
                    pageGeneration = eventGeneration,
                    runId = claim.activeRunId
                )
                synchronized(verifyContextLock) {
                    val active = activeVerifyContexts[taskUrl]
                    if (active != null) {
                        val upgrade = makeVerifyUpgrade(active, incomingContext)
                        if (upgrade == null) {
                            AppLogger.d(
                                "DETECTION_TASK: dedupe_skip mediaHost=$mediaHost " +
                                    "headers=${DetectionRequestContextPolicy.headerNames(resourceRequest.headers)} " +
                                    "generation=$eventGeneration runId=${claim.activeRunId}"
                            )
                        } else {
                            val existingPending = pendingVerifyUpgrades[taskUrl]
                            val chosen = if (existingPending == null) {
                                upgrade
                            } else {
                                makeVerifyUpgrade(existingPending, upgrade)
                            }
                            if (chosen != null) {
                                pendingVerifyUpgrades[taskUrl] = chosen
                                AppLogger.d(
                                    "DETECTION_TASK: dedupe_upgrade_recorded mediaHost=$mediaHost " +
                                        "headers=${DetectionRequestContextPolicy.headerNames(chosen.request.headers)} " +
                                        "generation=${chosen.pageGeneration} runId=${claim.activeRunId}"
                                )
                            }
                        }
                    }
                }
                return
            }

            is VerifyRunOwnership.ClaimResult.Granted -> {
                val context = VerifyRequestContext(
                    request = resourceRequest,
                    isM3u8 = isM3u8,
                    isMpd = isMpd,
                    hlsTitle = hlsTitle,
                    pageGeneration = eventGeneration,
                    runId = claim.runId
                )
                synchronized(verifyContextLock) {
                    activeVerifyContexts[taskUrl] = context
                    // 新任务已带着最新上下文接管，旧的待升级记录不再需要。
                    pendingVerifyUpgrades.remove(taskUrl)
                }
                if (claim.replacedPageGeneration != null) {
                    AppLogger.d(
                        "DETECTION_TASK: page_generation_takeover mediaHost=$mediaHost " +
                            "generation=${claim.replacedPageGeneration}->$eventGeneration " +
                            "runId=${claim.replacedRunId}->${context.runId}"
                    )
                }

                val jobKey = verifyJobKey(context.pageGeneration, taskUrl)
                val registered = verifyVideoLinkJobStorage.tryRegister(jobKey) { holder ->
                    AppLogger.d(
                        "DETECTION_TASK: source=verify registered mediaHost=$mediaHost " +
                            "headers=${DetectionRequestContextPolicy.headerNames(resourceRequest.headers)} " +
                            "generation=${context.pageGeneration} runId=${context.runId}"
                    )
                    markVerifyLoadingStarted(taskUrl, context)
                    showDetectionNotice(R.string.detection_status_checking)
                    if (!hasDetectedVideos.get()) {
                        setButtonState(DownloadButtonStateLoading())
                    }

                    io.reactivex.rxjava3.core.Observable.create<VerifyOutcome> { emitter ->
                        var info: VideoInfo? = null
                        var error: Throwable? = null
                        try {
                            val isUseLegacyDetection = settingsModel.isUseLegacyM3u8Detection.get()
                            if (!isUseLegacyDetection && (isM3u8 || isMpd)) {
                                info = videoRepository.getVideoInfoBySuperXDetector(
                                    resourceRequest, isM3u8, isMpd, settingsModel.isCheckOnAudio.get()
                                )
                            } else {
                                info = videoRepository.getVideoInfo(
                                    resourceRequest, false, settingsModel.isCheckOnAudio.get()
                                )
                            }
                        } catch (e: Throwable) {
                            error = e
                            AppLogger.e(
                                "DETECTION_TASK: verify_failed mediaHost=$mediaHost " +
                                    "generation=${context.pageGeneration} runId=${context.runId} " +
                                    "error=${e.javaClass.simpleName}"
                            )
                        }
                        emitter.onNext(VerifyOutcome(info = info, error = error))
                        emitter.onComplete()
                    }
                        .subscribeOn(baseSchedulers.videoService)
                        .observeOn(baseSchedulers.mainThread)
                        .doFinally {
                            // 取消/完成都走这里：加载状态、job 注册表与所有权分别按
                            // `(taskUrl, pageGeneration, runId)` 校验，旧任务不能影响新任务。
                            clearVerifyLoading(taskUrl, context)
                            verifyVideoLinkJobStorage.finish(jobKey, holder)
                            dispatchPendingVerifyUpgrade(taskUrl, context)
                        }
                        .subscribe(
                            { outcome ->
                                if (!isVerifyResultPublishable(taskUrl, context)) {
                                    AppLogger.d(
                                        "DETECTION_TASK: stale_result_dropped mediaHost=$mediaHost " +
                                            "generation=${context.pageGeneration} runId=${context.runId}"
                                    )
                                    return@subscribe
                                }
                                when {
                                    outcome.error != null -> setDetectionError(outcome.error)
                                    outcome.info != null && outcome.info.id.isNotEmpty() -> {
                                        val info = outcome.info
                                        if (info.isM3u8 && !hlsTitle.isNullOrEmpty()) {
                                            info.title = hlsTitle
                                        }
                                        pushNewVideoInfoToAll(info)
                                    }
                                    else -> setButtonState(DownloadButtonStateCanNotDownload())
                                }
                            },
                            { e ->
                                if (isVerifyResultPublishable(taskUrl, context)) {
                                    setDetectionError(e)
                                } else {
                                    AppLogger.d(
                                        "DETECTION_TASK: stale_error_dropped mediaHost=$mediaHost " +
                                            "generation=${context.pageGeneration} runId=${context.runId}"
                                    )
                                }
                            }
                        )
                }

                // 新任务已完成所有权转移并注册/加载；现在在锁外取消旧任务。旧任务
                // dispose 可能同步触发 doFinally，因此新 loading owner 已生效，旧清理会因
                // 身份不匹配被忽略。
                claim.replacedPageGeneration?.let { oldGeneration ->
                    verifyVideoLinkJobStorage.cancel(verifyJobKey(oldGeneration, taskUrl))
                }

                if (!registered) {
                    // 理论上不会发生：所有权在注册前已唯一占位。只清理本次自己的占位。
                    if (verifyRunOwnership.releaseIfOwner(
                            taskUrl,
                            context.pageGeneration,
                            context.runId
                        )
                    ) {
                        synchronized(verifyContextLock) {
                            if (activeVerifyContexts[taskUrl]?.runId == context.runId) {
                                activeVerifyContexts.remove(taskUrl)
                            }
                        }
                    }
                }
                return
            }
        }
    }

    private fun verifyJobKey(pageGeneration: Long, taskUrl: String): String =
        "$pageGeneration|$taskUrl"

    private fun isVerifyResultPublishable(taskUrl: String, context: VerifyRequestContext): Boolean {
        if (!isCurrentPageGeneration(context.pageGeneration)) return false
        return verifyRunOwnership.isOwner(taskUrl, context.pageGeneration, context.runId)
    }

    private fun dispatchPendingVerifyUpgrade(taskUrl: String, finished: VerifyRequestContext) {
        val retry = synchronized(verifyContextLock) {
            if (!verifyRunOwnership.releaseIfOwner(
                    taskUrl,
                    finished.pageGeneration,
                    finished.runId
                )
            ) {
                // 旧任务（含取消订阅或页面切换触发的 doFinally）已不再拥有该 URL，
                // 不得清理或派发后来启动的新任务。
                AppLogger.d(
                    "DETECTION_TASK: cleanup_skip_stale_run mediaHost=${finished.request.url.host} " +
                        "generation=${finished.pageGeneration} runId=${finished.runId}"
                )
                return@synchronized null
            }
            val active = activeVerifyContexts[taskUrl]
            if (active?.runId == finished.runId) {
                activeVerifyContexts.remove(taskUrl)
            }
            val pending = pendingVerifyUpgrades.remove(taskUrl) ?: return@synchronized null
            if (pending.pageGeneration != protectedMediaPageTracker.snapshot().generation) {
                AppLogger.d(
                    "DETECTION_TASK: pending_upgrade_drop_stale " +
                        "mediaHost=${pending.request.url.host} generation=${pending.pageGeneration}"
                )
                return@synchronized null
            }
            makeVerifyUpgrade(finished, pending)
        } ?: return

        if (retry.pageGeneration != protectedMediaPageTracker.snapshot().generation) return
        AppLogger.d(
            "DETECTION_TASK: rerun_with_upgraded_context mediaHost=${retry.request.url.host} " +
                "headers=${DetectionRequestContextPolicy.headerNames(retry.request.headers)} " +
                "generation=${retry.pageGeneration}"
        )
        startVerifyProcess(
            retry.request,
            retry.isM3u8,
            retry.isMpd,
            retry.hlsTitle,
            retry.pageGeneration
        )
    }

    /**
     * 返回可整组替换当前验证上下文的升级结果；若后到请求不能替换（缺少原认证信息、
     * 上下文不可比较、凭据变化未经分片验证或来源冲突），返回 null。绝不拼接两个请求的头。
     * `incomingSegmentVerified` 为预留参数：当前没有生产调用方传入 true，清单解析成功
     * 不等于分片可访问。
     */
    private fun makeVerifyUpgrade(
        active: VerifyRequestContext,
        incoming: VerifyRequestContext
    ): VerifyRequestContext? {
        if (active.pageGeneration != incoming.pageGeneration) return null
        val merged = DetectionRequestContextPolicy.mergeVerifyContext(
            active = active.request,
            incoming = incoming.request,
            activeIsM3u8 = active.isM3u8,
            incomingIsM3u8 = incoming.isM3u8,
            activeIsMpd = active.isMpd,
            incomingIsMpd = incoming.isMpd
        ) ?: return null
        return VerifyRequestContext(
            request = merged.request,
            isM3u8 = merged.isM3u8,
            isMpd = merged.isMpd,
            hlsTitle = incoming.hlsTitle?.takeIf { it.isNotBlank() } ?: active.hlsTitle,
            pageGeneration = active.pageGeneration,
            runId = active.runId
        )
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
            AppLogger.d("SKIP SHORT VIDEO INFO: durationMs=${newInfo.duration} ${videoLogSummary(newInfo)}")
            return
        }

        val detectedVideos = detectedVideosList.get() ?: emptySet()

        val duplicate = detectedVideos.firstOrNull { isVideoInfoDuplicate(it, newInfo) }
        if (duplicate != null) {
            val merged = mergeDuplicateVideoInfo(duplicate, newInfo)
            setDetectedVideosNow(detectedVideos - duplicate + merged)
            setButtonState(DownloadButtonStateCanDownload(merged))
            // 合并后立即把旧选择键升级为新身份，但不改变用户实际选中的那条 format。
            reselectAfterMerge(merged)
            AppLogger.d("MERGED DUPLICATED VIDEO INFO: ${videoLogSummary(newInfo)}")
            return
        }

        AppLogger.d(
            "PUSHING ${videoLogSummary(newInfo)} listSize=${detectedVideos.size + 1}"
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
            val merged = mergeDuplicateVideoInfo(duplicate, newInfo)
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
            if (!imageProbeGate.tryAcquire(pageGeneration, probeIdentity)) {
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
                imageProbeGate.release(pageGeneration, probeIdentity)
            }
        }
    }

    fun currentPageGeneration(): Long = protectedMediaPageTracker.snapshot().generation

    fun isCurrentPageGeneration(pageGeneration: Long): Boolean =
        protectedMediaPageTracker.snapshot().generation == pageGeneration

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
        val resolved = reselectKey(videoInfo, current[videoInfo.id]) ?: return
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

        val currentGeneration = protectedMediaPageTracker.snapshot().generation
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

            val result = mergeDuplicateVideoInfo(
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

    protected fun isVideoInfoDuplicate(existing: VideoInfo, newInfo: VideoInfo): Boolean {
        val existingUrls = mediaIdentityUrls(existing)
        val newUrls = mediaIdentityUrls(newInfo)
        if (existingUrls.isNotEmpty() && newUrls.isNotEmpty() && existingUrls.any { it in newUrls }) {
            return true
        }

        val existingPage = normalizeMediaUrl(existing.originalUrl)
        val newPage = normalizeMediaUrl(newInfo.originalUrl)
        val samePage = existingPage.isNotBlank() && existingPage == newPage
        val sameTitle = normalizeTitle(existing.title).isNotBlank() &&
            normalizeTitle(existing.title) == normalizeTitle(newInfo.title)
        val durationClose = durationsClose(existing, newInfo)

        return samePage && (sameTitle || durationClose)
    }

    private fun mergeDuplicateVideoInfo(existing: VideoInfo, newInfo: VideoInfo): VideoInfo {
        // 身份必须按「该 format 自己的来源」计算：合并后的 VideoInfo 携带的是 VideoInfo 级标记，
        // 用它给 newInfo 的 format 算身份会把来源信息污染掉（进而把直链格式误判成其它策略）。
        // 相同选择键时保留先出现的顺序，但若后到候选带来同一来源页面上更完整的请求上下文
        // （例如补上了 Origin），则整组成组替换该 format 的请求上下文。
        val mergedByKey = linkedMapOf<String, VideoFormatEntity>()
        existing.formats.formats.forEach { format ->
            val key = VideoFormatUi.selectionKey(existing, format)
            if (!mergedByKey.containsKey(key)) {
                mergedByKey[key] = format
            }
        }
        newInfo.formats.formats.forEach { format ->
            val key = VideoFormatUi.selectionKey(newInfo, format)
            val current = mergedByKey[key]
            if (current == null) {
                mergedByKey[key] = format
            } else {
                val merged = DetectionRequestContextPolicy.chooseFormatContext(current, format)
                if (merged !== current) {
                    AppLogger.d(
                        "DETECTION_MERGE: context_updated mediaHost=${formatMediaHost(merged)} " +
                            "headers=${DetectionRequestContextPolicy.formatHeaderNames(merged)}"
                    )
                    mergedByKey[key] = merged
                } else {
                    AppLogger.d(
                        "DETECTION_MERGE: kept_existing mediaHost=${formatMediaHost(current)} " +
                            "headers=${DetectionRequestContextPolicy.formatHeaderNames(current)}"
                    )
                }
            }
        }

        return existing.copy(
            title = existing.title.ifBlank { newInfo.title },
            ext = existing.ext.ifBlank { newInfo.ext },
            thumbnail = existing.thumbnail.ifBlank { newInfo.thumbnail },
            duration = maxOf(existing.duration, newInfo.duration),
            originalUrl = existing.originalUrl.ifBlank { newInfo.originalUrl },
            downloadUrls = (existing.downloadUrls + newInfo.downloadUrls)
                .distinctBy { normalizeMediaUrl(it.url) },
            formats = VideFormatEntityList(mergedByKey.values.toList()),
            // legacy compatibility mirror，仅用于展示/旧逻辑读取；路由权威是 DownloadEngineKindResolver。
            isRegularDownload = existing.isRegularDownload && newInfo.isRegularDownload,
            isLive = existing.isLive || newInfo.isLive,
            isDetectedBySuperX = existing.isDetectedBySuperX || newInfo.isDetectedBySuperX
        )
    }

    private fun formatMediaHost(format: VideoFormatEntity): String {
        return format.manifestUrl?.toHttpUrlOrNull()?.host
            ?: format.url?.toHttpUrlOrNull()?.host
            ?: "unknown"
    }

    private fun videoLogSummary(videoInfo: VideoInfo): String {
        val hosts = videoInfo.formats.formats
            .map { formatMediaHost(it) }
            .filter { it != "unknown" }
            .distinct()
            .take(3)
            .joinToString(",")
            .ifBlank { "unknown" }
        return "id=${videoInfo.id} formats=${videoInfo.formats.formats.size} " +
            "isM3u8=${videoInfo.isM3u8} hosts=$hosts"
    }

    /**
     * 选择键迁移：**保持用户原来实际选中的那条 format**，只把旧 key 升级成新身份；
     * 只有旧 key 完全解析不到任何 format 时才退回到默认最优。
     *
     * 不得写成「重新跑一遍 best selection」——那会在 merge 进来一条 1080p 后
     * 把用户刚刚手动选的 720p 自动改掉。
     */
    private fun reselectKey(info: VideoInfo, oldKey: String?): String? {
        if (oldKey != null) {
            val preserved = VideoFormatUi.findFormat(info, oldKey)
            if (preserved != null) {
                return VideoFormatUi.selectionKey(info, preserved)
            }
        }
        return VideoFormatUi.defaultSelectionKey(info)
    }

    /** 合并/刷新后统一入口：把该视频的选中值迁移到新身份（无选中时不启发式选中）。 */
    private fun reselectAfterMerge(info: VideoInfo) {
        runOnMain {
            val current = selectedFormats.get().orEmpty()
            val oldKey = current[info.id] ?: return@runOnMain
            val migrated = reselectKey(info, oldKey) ?: return@runOnMain
            if (migrated != oldKey && migrated != "unknown") {
                selectedFormats.set(current + (info.id to migrated))
            }
        }
    }

    private fun normalizeTitle(title: String): String {
        return title.lowercase()
            .replace(Regex("""\.[a-z0-9]{2,5}$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun durationsClose(existing: VideoInfo, newInfo: VideoInfo): Boolean {
        val existingDuration = detectedDurationMs(existing)
        val newDuration = detectedDurationMs(newInfo)
        if (existingDuration <= 0 || newDuration <= 0) {
            return false
        }

        return abs(existingDuration - newDuration) <= 2_000L
    }

    protected fun shouldSkipShortVideo(info: VideoInfo): Boolean {
        if (!settingsModel.isFilterShortVideos.get() || info.isLive) {
            return false
        }

        val duration = detectedDurationMs(info)
        val minimumDurationMs =
            (settingsModel.shortVideoFilterDurationSeconds.get().coerceIn(5, 120)) * 1_000L
        return duration in 1 until minimumDurationMs
    }

    private fun detectedDurationMs(info: VideoInfo): Long {
        val formatDuration = info.formats.formats.mapNotNull { it.duration }.maxOrNull() ?: 0L
        return maxOf(info.duration, formatDuration)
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

        val disposable = io.reactivex.rxjava3.core.Observable.create<Unit> {
            if (request.url.toString().contains(".mp4")) {
                setButtonState(DownloadButtonStateLoading())
            }
            updateRegularLoading(request.url.toString(), true)
            propagateCheckJob(uriString, headers, isCheckOnAudio, isCheckOnVideo)
            it.onComplete()
        }.doFinally {
            updateRegularLoading(request.url.toString(), false)
        }.doOnError { e ->
            AppLogger.e("Detection: regularCheck failed mediaHost=${clearedUrl.toHttpUrlOrNull()?.host ?: "unknown"} error=${DiagnosticLogRedaction.errorType(e)}")
            setDetectionError(e)
        }.onErrorComplete().subscribeOn(baseSchedulers.io).subscribe()

        return disposable
    }

    override fun cancelAllCheckJobs() {
        synchronized(verifyLoadingLock) {
            verifyLoadingOwners.clear()
        }
        setRegularLoadingSet(emptySet())
        setM3u8LoadingSet(emptySet())
        synchronized(verifyContextLock) {
            activeVerifyContexts.clear()
            pendingVerifyUpgrades.clear()
        }
        verifyRunOwnership.clear()
        // 取消可能同步触发各任务的 doFinally；所有权和状态已先清理，且此处没有持锁。
        verifyVideoLinkJobStorage.cancelAll()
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
        val sorted = DetectedMediaPresentation.sort(videos.toList(), pageMediaMetadata)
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

    private fun setRegularLoadingSet(loadings: Set<String>) {
        runOnMain {
            regularLoadingList.set(loadings)
            updateDetectionStatusAfterLoadingChange()
        }
    }

    private fun setM3u8LoadingSet(loadings: Set<String>) {
        runOnMain {
            m3u8LoadingList.set(loadings)
            updateDetectionStatusAfterLoadingChange()
        }
    }

    private fun markVerifyLoadingStarted(taskUrl: String, context: VerifyRequestContext) {
        synchronized(verifyLoadingLock) {
            verifyLoadingOwners[taskUrl] = VerifyLoadingOwner(
                taskUrl = taskUrl,
                pageGeneration = context.pageGeneration,
                runId = context.runId
            )
        }
        runOnMain {
            if (!isVerifyLoadingOwner(taskUrl, context.pageGeneration, context.runId)) {
                return@runOnMain
            }
            val current = m3u8LoadingList.get().orEmpty()
            if (taskUrl !in current) {
                m3u8LoadingList.set(current + taskUrl)
                updateDetectionStatusAfterLoadingChange()
            }
        }
    }

    private fun clearVerifyLoading(taskUrl: String, context: VerifyRequestContext) {
        runOnMain {
            val owned = synchronized(verifyLoadingLock) {
                val owner = verifyLoadingOwners[taskUrl]
                if (owner == null ||
                    owner.pageGeneration != context.pageGeneration ||
                    owner.runId != context.runId
                ) {
                    false
                } else {
                    verifyLoadingOwners.remove(taskUrl)
                    true
                }
            }
            if (!owned) return@runOnMain
            val current = m3u8LoadingList.get().orEmpty()
            if (taskUrl in current) {
                m3u8LoadingList.set(current - taskUrl)
                updateDetectionStatusAfterLoadingChange()
            }
        }
    }

    private fun isVerifyLoadingOwner(
        taskUrl: String,
        pageGeneration: Long,
        runId: Long
    ): Boolean = synchronized(verifyLoadingLock) {
        val owner = verifyLoadingOwners[taskUrl]
        owner?.taskUrl == taskUrl &&
            owner.pageGeneration == pageGeneration &&
            owner.runId == runId
    }

    private fun updateRegularLoading(url: String, isLoading: Boolean) {
        runOnMain {
            val current = regularLoadingList.get().orEmpty()
            val updated = if (isLoading) current + url else current - url
            regularLoadingList.set(updated)
            updateDetectionStatusAfterLoadingChange()
        }
    }

    fun updateM3u8Loading(url: String, isLoading: Boolean) {
        runOnMain {
            val current = m3u8LoadingList.get().orEmpty()
            val updated = if (isLoading) current + url else current - url
            m3u8LoadingList.set(updated)
            updateDetectionStatusAfterLoadingChange()
        }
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
