package com.myAllVideoBrowser.util

import android.content.Context
import com.google.gson.Gson
import com.myAllVideoBrowser.data.local.GeneratedProxyCreds
import com.myAllVideoBrowser.data.local.model.BrowserSessionTab
import com.myAllVideoBrowser.data.local.model.Proxy
import com.myAllVideoBrowser.util.preferences.AppearancePreferences
import com.myAllVideoBrowser.util.preferences.BrowserPreferences
import com.myAllVideoBrowser.util.preferences.DetectionPreferences
import com.myAllVideoBrowser.util.preferences.DownloadPreferences
import com.myAllVideoBrowser.util.preferences.NetworkPreferences
import com.myAllVideoBrowser.util.storage.StoragePreferences
import com.myAllVideoBrowser.util.storage.StorageSelection
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SharedPrefHelper @Inject constructor(
    context: Context,
    appUtil: AppUtil
) : StoragePreferences {
    companion object {
        const val PREF_KEY = "settings_prefs"
        const val REGULAR_THREAD_COUNT = "REGULAR_THREAD_COUNT"
        val DEFAULT_SEARCH_ENGINE = SearchEngine.BAIDU
    }

    enum class SearchEngine(val prefValue: String) {
        BING("bing"),
        DUCKDUCKGO("duckduckgo"),
        BAIDU("baidu"),
        GOOGLE("google")
    }

    private val gson = Gson()
    private val sharedPreferences = context.getSharedPreferences(PREF_KEY, Context.MODE_PRIVATE)
    internal val browser = BrowserPreferences(sharedPreferences, gson)
    internal val detection = DetectionPreferences(sharedPreferences)
    internal val network = NetworkPreferences(sharedPreferences, gson)
    internal val appearance = AppearancePreferences(sharedPreferences, context, appUtil)
    internal val download = DownloadPreferences(sharedPreferences)

    fun saveIsDesktop(isDesktop: Boolean) = browser.saveIsDesktop(isDesktop)
    fun getIsDesktop(): Boolean = browser.getIsDesktop()
    fun saveIsAutoTranslatePages(isAutoTranslate: Boolean) =
        browser.saveIsAutoTranslatePages(isAutoTranslate)
    fun isAutoTranslatePages(): Boolean = browser.isAutoTranslatePages()
    fun setIsAdBlockingEnabled(isEnabled: Boolean) = browser.setIsAdBlockingEnabled(isEnabled)
    fun isAdBlockingEnabled(): Boolean = browser.isAdBlockingEnabled()
    fun getIsDrmEnabled(): Boolean = browser.getIsDrmEnabled()
    fun setIsDrmEnabled(isEnabled: Boolean) = browser.setIsDrmEnabled(isEnabled)
    fun getSavedBrowserSessionTabs(): List<BrowserSessionTab> = browser.getSavedBrowserSessionTabs()
    fun saveBrowserSessionTabs(tabs: List<BrowserSessionTab>, currentIndex: Int) =
        browser.saveBrowserSessionTabs(tabs, currentIndex)
    fun restoreBrowserSessionCurrentIndex(): Int = browser.restoreBrowserSessionCurrentIndex()
    fun setSearchEngine(engine: SearchEngine) = browser.setSearchEngine(engine)
    fun getSearchEngine(): SearchEngine = browser.getSearchEngine()
    fun getSearchUrlPattern(): String = browser.getSearchUrlPattern()
    fun hasMigratedHomeDefaultSites(): Boolean = browser.hasMigratedHomeDefaultSites()
    fun setHasMigratedHomeDefaultSites(hasMigrated: Boolean) =
        browser.setHasMigratedHomeDefaultSites(hasMigrated)

    fun saveIsFindByUrl(isFind: Boolean) = detection.saveIsFindByUrl(isFind)
    fun isFindVideoByUrl(): Boolean = detection.isFindVideoByUrl()
    fun saveIsFilterShortVideos(isFilter: Boolean) = detection.saveIsFilterShortVideos(isFilter)
    fun isFilterShortVideos(): Boolean = detection.isFilterShortVideos()
    fun saveShortVideoFilterDurationSeconds(seconds: Int) =
        detection.saveShortVideoFilterDurationSeconds(seconds)
    fun getShortVideoFilterDurationSeconds(): Int = detection.getShortVideoFilterDurationSeconds()
    fun saveIsCheck(isCheck: Boolean) = detection.saveIsCheck(isCheck)
    fun isCheckEveryRequestOnVideo(): Boolean = detection.isCheckEveryRequestOnVideo()
    fun isShowVideoAlert(): Boolean = detection.isShowVideoAlert()
    fun setIsShowVideoAlert(isShow: Boolean) = detection.setIsShowVideoAlert(isShow)
    fun isShowActionButton(): Boolean = detection.isShowActionButton()
    fun setIsShowActionButton(isShow: Boolean) = detection.setIsShowActionButton(isShow)
    fun getVideoDetectionThreshold(): Int = detection.getVideoDetectionThreshold()
    fun setVideoDetectionThreshold(count: Int) = detection.setVideoDetectionThreshold(count)
    fun getIsCheckEveryOnM3u8(): Boolean = detection.getIsCheckEveryOnM3u8()
    fun saveIsCheckEveryOnM3u8(isCheck: Boolean) = detection.saveIsCheckEveryOnM3u8(isCheck)
    fun getIsCheckOnAudio(): Boolean = detection.getIsCheckOnAudio()
    fun saveIsCheckOnAudio(isCheck: Boolean) = detection.saveIsCheckOnAudio(isCheck)
    fun getIsForceStreamDetection(): Boolean = detection.getIsForceStreamDetection()
    fun setIsForceStreamDetection(isForce: Boolean) = detection.setIsForceStreamDetection(isForce)
    fun getIsUseLegacyM3u8Detection(): Boolean = detection.getIsUseLegacyM3u8Detection()
    fun setIsUseLegacyM3u8Detection(isUse: Boolean) = detection.setIsUseLegacyM3u8Detection(isUse)
    fun saveVideoDetectionButtonPosition(xRatio: Float, yRatio: Float) =
        detection.saveVideoDetectionButtonPosition(xRatio, yRatio)
    fun getVideoDetectionButtonPosition(): Pair<Float, Float>? = detection.getVideoDetectionButtonPosition()

    fun getIsProxyOn(): Boolean = network.getIsProxyOn()
    fun setIsProxyOn(isTurnedOn: Boolean) = network.setIsProxyOn(isTurnedOn)
    fun getUserProxyChain(): Array<Proxy> = network.getUserProxyChain()
    fun saveUserProxyChain(proxies: Array<Proxy>) = network.saveUserProxyChain(proxies)
    fun setGeneratedCreds(creds: GeneratedProxyCreds) = network.setGeneratedCreds(creds)
    fun getGeneratedCreds(): GeneratedProxyCreds = network.getGeneratedCreds()
    fun getIsDohOn(): Boolean = network.getIsDohOn()
    fun setIsDohOn(isOn: Boolean) = network.setIsDohOn(isOn)
    fun saveSelectedDnsProvider(providerName: String) = network.saveSelectedDnsProvider(providerName)
    fun getSelectedDnsProvider(): String? = network.getSelectedDnsProvider()
    fun saveCustomDnsUrl(url: String) = network.saveCustomDnsUrl(url)
    fun getCustomDnsUrl(): String = network.getCustomDnsUrl()

    fun getIsFirstStart(): Boolean = appearance.getIsFirstStart()
    fun setIsFirstStart(isFirstStart: Boolean) = appearance.setIsFirstStart(isFirstStart)
    fun isDarkMode(): Boolean = appearance.isDarkMode()
    fun isAutoTheme(): Boolean = appearance.isAutoTheme()
    fun setIsAutoTheme(isAuto: Boolean) = appearance.setIsAutoTheme(isAuto)
    fun setIsDarkMode(isDarkMode: Boolean) = appearance.setIsDarkMode(isDarkMode)
    fun getIsAutoPipEnabled(): Boolean = appearance.getIsAutoPipEnabled()
    fun setIsAutoPipEnabled(enabled: Boolean) = appearance.setIsAutoPipEnabled(enabled)
    fun getIsLockPortrait(): Boolean = appearance.getIsLockPortrait()
    fun setIsLockPortrait(isLock: Boolean) = appearance.setIsLockPortrait(isLock)

    override fun readStorage(): StorageSelection = download.readStorage()
    override fun writeStorage(selection: StorageSelection) = download.writeStorage(selection)
    fun getIsExternalUse(): Boolean = download.getIsExternalUse()
    fun setIsExternalUse(isExternalUse: Boolean) = download.setIsExternalUse(isExternalUse)
    fun getIsAppDirUse(): Boolean = download.getIsAppDirUse()
    fun setIsAppDirUse(isAppDirUse: Boolean) = download.setIsAppDirUse(isAppDirUse)
    fun getRegularDownloaderThreadCount(): Int = download.getRegularDownloaderThreadCount()
    fun setRegularDownloaderThreadCount(count: Int) = download.setRegularDownloaderThreadCount(count)
    fun getM3u8DownloaderThreadCount(): Int = download.getM3u8DownloaderThreadCount()
    fun setM3u8DownloaderThreadCount(count: Int) = download.setM3u8DownloaderThreadCount(count)
    fun getMaxConcurrentDownloads(): Int = download.getMaxConcurrentDownloads()
    fun setMaxConcurrentDownloads(count: Int) = download.setMaxConcurrentDownloads(count)
    fun getIsForceStreamDownload(): Boolean = download.getIsForceStreamDownload()
    fun setIsForceStreamDownload(isForce: Boolean) = download.setIsForceStreamDownload(isForce)
    fun getIsProcessDownloadFfmpeg(): Boolean = download.getIsProcessDownloadFfmpeg()
    fun setIsProcessDownloadFfmpeg(isProcessFfmpeg: Boolean) =
        download.setIsProcessDownloadFfmpeg(isProcessFfmpeg)
    fun getIsProcessOnlyLiveDownloadFfmpeg(): Boolean = download.getIsProcessOnlyLiveDownloadFfmpeg()
    fun setIsProcessOnlyLiveDownloadFfmpeg(isProcessFfmpeg: Boolean) =
        download.setIsProcessOnlyLiveDownloadFfmpeg(isProcessFfmpeg)
    fun setIsInterruptInterceptedResources(isTurnedOn: Boolean) =
        download.setIsInterruptInterceptedResources(isTurnedOn)
    fun getIsInterruptInterceptedResources(): Boolean = download.getIsInterruptInterceptedResources()
    fun setDownloadFilenameTemplate(template: String) = download.setDownloadFilenameTemplate(template)
    fun getDownloadFilenameTemplate(): String = download.getDownloadFilenameTemplate()
}
