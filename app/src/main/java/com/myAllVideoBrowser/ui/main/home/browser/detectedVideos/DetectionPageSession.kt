package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

/** One per browser tab. Service workers have an independent lifetime and tracker. */
internal class DetectionPageSession {
    enum class Start { DUPLICATE, RESTORED, NEW }

    private val tracker = ProtectedMediaPageTracker()
    val imageProbes = ImageProbeGate()
    private var lastUrl = ""
    private var handledStart = false
    private var epoch = 0L
    private val checks = mutableSetOf<RegularCheck>()

    // A burst of regular checks may have the same URL. Each completion removes only its own item.
    class RegularCheck(val url: String, val page: Long, val epoch: Long)

    @Synchronized
    fun regular(url: String): RegularCheck =
        RegularCheck(url, generation, epoch).also(checks::add)

    @Synchronized
    fun accepts(check: RegularCheck) = check.page == generation && check.epoch == epoch

    @Synchronized
    fun finish(check: RegularCheck) {
        checks.remove(check)
    }

    @Synchronized
    fun loadingUrls(): Set<String> = checks.mapTo(linkedSetOf()) { it.url }

    @Synchronized
    fun invalidateChecks() {
        epoch++
        checks.clear()
    }


    @Volatile
    var metadata = PageMediaMetadata()
        private set

    val generation get() = tracker.snapshot().generation

    @Synchronized
    fun begin(url: String): Long {
        invalidateChecks()
        val page = tracker.beginPage(url)
        metadata = PageMediaMetadata(pageUrl = page.pageUrl)
        return page.generation
    }

    @Synchronized
    fun start(url: String, initialUrl: String): Start {
        if (url == lastUrl) return Start.DUPLICATE
        lastUrl = url
        val restored = keepOnStart(url, initialUrl, handledStart)
        handledStart = true
        return if (restored) Start.RESTORED else Start.NEW
    }

    @Synchronized
    fun reload(url: String) {
        lastUrl = url
    }

    @Synchronized
    fun update(expected: Long, value: PageMediaMetadata): Boolean {
        if (generation != expected) return false
        metadata = value
        return true
    }

    fun markProtected(expected: Long) = tracker.markProtectedMedia(expected) != null

    companion object {
        fun keepOnStart(url: String, initialUrl: String, handled: Boolean) =
            !handled && url == initialUrl
    }
}
