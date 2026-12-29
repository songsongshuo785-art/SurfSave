package com.myAllVideoBrowser.ui.main.settings

import androidx.appcompat.app.AppCompatDelegate
import androidx.databinding.ObservableBoolean
import androidx.databinding.ObservableField
import androidx.databinding.ObservableInt
import androidx.lifecycle.viewModelScope
import com.myAllVideoBrowser.util.storage.StorageSelection
//import com.allVideoDownloaderXmaster.OpenForTesting
import com.myAllVideoBrowser.migration.MigrationManager
import com.myAllVideoBrowser.migration.PrivateVideoMoveResult
import com.myAllVideoBrowser.migration.PrivateVideoSummary
import com.myAllVideoBrowser.ui.main.base.BaseViewModel
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.CookieProfileStore
import com.myAllVideoBrowser.util.DownloadFilenameTemplate
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.SingleLiveEvent
import com.myAllVideoBrowser.util.YtdlpUpdateManager
import com.myAllVideoBrowser.util.VideoDetectionThresholdSlider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.max

enum class StorageType {
    SD, HIDDEN, HIDDEN_SD
}

//@OpenForTesting
class SettingsViewModel @Inject constructor(
    private val sharedPrefHelper: SharedPrefHelper,
    private val cookieProfileStore: CookieProfileStore,
    private val ytdlpUpdateManager: YtdlpUpdateManager,
    private val fileUtil: FileUtil,
    private val migrationManager: MigrationManager,
) :
    BaseViewModel() {
    val isDrmEnabled = ObservableBoolean(false)
    val regularThreadsCount = ObservableInt(1)
    val m3u8ThreadsCount = ObservableInt(4)
    val maxConcurrentDownloads = ObservableInt(2)
    val videoDetectionThreshold = ObservableInt(4 * 1024 * 1024)
    val storageType = ObservableField(StorageType.SD)
    val storagePath = ObservableField("")
    val privateVideoSummary = ObservableField(PrivateVideoSummary())
    val confirmPrivateStorageEvent = SingleLiveEvent<StorageType>()
    val privateVideoMoveEvent = SingleLiveEvent<PrivateVideoMoveResult>()
    val privateVideoMoveFailedEvent = SingleLiveEvent<String>()

    val clearCookiesEvent = SingleLiveEvent<Void?>()
    val openVideoFolderEvent = SingleLiveEvent<Void?>()
    val openProxySettingsEvent = SingleLiveEvent<Void?>()
    val openMigrationCenterEvent = SingleLiveEvent<Void?>()
    val openCookieImportEvent = SingleLiveEvent<Void?>()
    val openCookieExportEvent = SingleLiveEvent<String>()
    val isDesktopMode = ObservableBoolean(false)
    val isDarkMode = ObservableBoolean(false)
    val isAutoPipEnabled = ObservableBoolean(false)
    val isAutoDarkMode = ObservableBoolean(true)
    val isLockPortrait = ObservableBoolean(false)
    val isCheckIfEveryRequestOnM3u8 = ObservableBoolean(true)
    val isCheckOnAudio = ObservableBoolean(true)
    val isForceStreamDownloading = ObservableBoolean(false)
    val isForceStreamDetection = ObservableBoolean(false)
    val isAlwaysRemuxRegularDownloads = ObservableBoolean(false)
    val isRemuxOnlyLiveRegularDownloads = ObservableBoolean(false)
    val isInterruptIntreceptedResources = ObservableBoolean(false)
    val isUseLegacyM3u8Detection = ObservableBoolean(false)
    val searchEngine = ObservableField(SharedPrefHelper.DEFAULT_SEARCH_ENGINE)
    val filenameTemplate = ObservableField(DownloadFilenameTemplate.DEFAULT_TEMPLATE)
    val cookieProfileSummary = ObservableField("")
    val ytdlpVersion = ObservableField("")
    val ytdlpUpdateStatus = ObservableField("")
    val isYtdlpUpdating = ObservableBoolean(false)
    val isAutoTranslatePages = ObservableBoolean(false)
    val isAdBlockingEnabled = ObservableBoolean(false)
    val shortVideoFilterDurationSeconds = ObservableInt(40)
    private val isShowVideoActionButton = ObservableBoolean(true)
    private val isShowVideoAlert = ObservableBoolean(true)
    private val isCheckEveryRequestOnVideo = ObservableBoolean(true)
    private val isFindVideoByUrl = ObservableBoolean(true)
    val isFilterShortVideos = ObservableBoolean(true)

    override fun start() {
        viewModelScope.launch(Dispatchers.IO) {
            // 2. INITIALIZE ITS VALUE FROM SHARED PREFERENCES
            isUseLegacyM3u8Detection.set(sharedPrefHelper.detection.getIsUseLegacyM3u8Detection())
            isAlwaysRemuxRegularDownloads.set(sharedPrefHelper.download.getIsProcessDownloadFfmpeg())
            isRemuxOnlyLiveRegularDownloads.set(sharedPrefHelper.download.getIsProcessOnlyLiveDownloadFfmpeg())
            isForceStreamDownloading.set(sharedPrefHelper.download.getIsForceStreamDownload())
            isForceStreamDetection.set(sharedPrefHelper.detection.getIsForceStreamDetection())
            isInterruptIntreceptedResources.set(sharedPrefHelper.download.getIsInterruptInterceptedResources())
            isCheckIfEveryRequestOnM3u8.set(sharedPrefHelper.detection.getIsCheckEveryOnM3u8())
            isDesktopMode.set(sharedPrefHelper.browser.getIsDesktop())
            isShowVideoAlert.set(sharedPrefHelper.detection.isShowVideoAlert())
            isShowVideoActionButton.set(sharedPrefHelper.detection.isShowActionButton())
            isCheckEveryRequestOnVideo.set(sharedPrefHelper.detection.isCheckEveryRequestOnVideo())
            isFindVideoByUrl.set(sharedPrefHelper.detection.isFindVideoByUrl())
            isFilterShortVideos.set(sharedPrefHelper.detection.isFilterShortVideos())
            shortVideoFilterDurationSeconds.set(sharedPrefHelper.detection.getShortVideoFilterDurationSeconds())
            isAutoTranslatePages.set(sharedPrefHelper.browser.isAutoTranslatePages())
            isAdBlockingEnabled.set(sharedPrefHelper.browser.isAdBlockingEnabled())
            searchEngine.set(sharedPrefHelper.browser.getSearchEngine())
            filenameTemplate.set(sharedPrefHelper.download.getDownloadFilenameTemplate())
            refreshCookieProfileSummary()
            refreshYtdlpState()
            isAutoDarkMode.set(sharedPrefHelper.appearance.isAutoTheme())
            val isDark = sharedPrefHelper.appearance.isDarkMode()
            setDarkMode(isDark)
            isDarkMode.set(isDark)
            isAutoPipEnabled.set(sharedPrefHelper.appearance.getIsAutoPipEnabled())
            regularThreadsCount.set(sharedPrefHelper.download.getRegularDownloaderThreadCount())
            m3u8ThreadsCount.set(sharedPrefHelper.download.getM3u8DownloaderThreadCount())
            maxConcurrentDownloads.set(sharedPrefHelper.download.getMaxConcurrentDownloads())
            isCheckOnAudio.set(sharedPrefHelper.detection.getIsCheckOnAudio())
            val storedDetectionThreshold = sharedPrefHelper.detection.getVideoDetectionThreshold()
            val normalizedDetectionThreshold =
                VideoDetectionThresholdSlider.normalizeBytes(storedDetectionThreshold)
            videoDetectionThreshold.set(normalizedDetectionThreshold)
            if (normalizedDetectionThreshold != storedDetectionThreshold) {
                sharedPrefHelper.detection.setVideoDetectionThreshold(normalizedDetectionThreshold)
            }
            isLockPortrait.set(sharedPrefHelper.appearance.getIsLockPortrait())
            isDrmEnabled.set(sharedPrefHelper.browser.getIsDrmEnabled())
            runOnMain { storageType.set(fileUtil.downloadStorage.selection.toUiType()) }
            refreshStorageInfo()
        }
    }

    override fun stop() {
    }

    fun setIsDrmEnabled(isEnabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (isDrmEnabled.get() != isEnabled) {
                isDrmEnabled.set(isEnabled)
                sharedPrefHelper.browser.setIsDrmEnabled(isEnabled)
            }
        }
    }

    fun setSearchEngine(engine: SharedPrefHelper.SearchEngine) {
        viewModelScope.launch(Dispatchers.IO) {
            searchEngine.set(engine)
            sharedPrefHelper.browser.setSearchEngine(engine)
        }
    }

    fun setFilenameTemplate(template: String) {
        viewModelScope.launch(Dispatchers.IO) {
            filenameTemplate.set(template)
            sharedPrefHelper.download.setDownloadFilenameTemplate(template)
        }
    }

    fun resetFilenameTemplate() {
        setFilenameTemplate(DownloadFilenameTemplate.DEFAULT_TEMPLATE)
    }

    fun requestCookieImport() {
        openCookieImportEvent.call()
    }

    fun requestCookieExport() {
        viewModelScope.launch(Dispatchers.IO) {
            val exported = cookieProfileStore.exportAllProfiles()
            runOnMain {
                openCookieExportEvent.value = exported
            }
        }
    }

    fun importCookieProfile(displayName: String, content: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                cookieProfileStore.importNetscapeProfile(displayName, content)
            }.onSuccess {
                refreshCookieProfileSummary()
            }.onFailure {
                cookieProfileSummary.set(it.message ?: "Cookie profile import failed")
            }
        }
    }

    fun updateYtdlpStable() {
        viewModelScope.launch(Dispatchers.IO) {
            if (isYtdlpUpdating.get()) {
                return@launch
            }
            isYtdlpUpdating.set(true)
            ytdlpUpdateStatus.set("Updating...")
            val state = ytdlpUpdateManager.updateStable()
            ytdlpVersion.set(state.versionName)
            ytdlpUpdateStatus.set(state.lastResult)
            isYtdlpUpdating.set(false)
        }
    }

    fun setUseLegacyM3u8Detection(isTurnedOn: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isUseLegacyM3u8Detection.set(isTurnedOn)
            sharedPrefHelper.detection.setIsUseLegacyM3u8Detection(isTurnedOn)
        }
    }

    fun setIsRemuxOnlyLiveRegularDownloads(isTurnedOn: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isRemuxOnlyLiveRegularDownloads.set(isTurnedOn)
            sharedPrefHelper.download.setIsProcessOnlyLiveDownloadFfmpeg(isTurnedOn)
        }
    }

    fun setIsRemuxOnlyRegularDownloads(isTurnedOn: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isAlwaysRemuxRegularDownloads.set(isTurnedOn)
            sharedPrefHelper.download.setIsProcessDownloadFfmpeg(isTurnedOn)
        }
    }


    fun setForceStreamDownloading(isTurnedOn: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isForceStreamDownloading.set(isTurnedOn)
            sharedPrefHelper.download.setIsForceStreamDownload(isTurnedOn)
        }
    }

    fun setForceStreamDetection(isTurnedOn: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isForceStreamDetection.set(isTurnedOn)
            sharedPrefHelper.detection.setIsForceStreamDetection(isTurnedOn)
        }
    }

    fun setIsLockPortrait(isLock: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isLockPortrait.set(isLock)
            sharedPrefHelper.appearance.setIsLockPortrait(isLock)
        }
    }

    fun clearCookies() {
        clearCookiesEvent.call()
    }

    fun setIsInterruptInterceptedResources(isTurnedOn: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isInterruptIntreceptedResources.set(isTurnedOn)
            sharedPrefHelper.download.setIsInterruptInterceptedResources(isTurnedOn)
        }
    }


    fun openVideoFolder() {
        openVideoFolderEvent.call()
    }

    fun openProxySettings() {
        openProxySettingsEvent.call()
    }

    fun openMigrationCenter() {
        openMigrationCenterEvent.call()
    }

    private fun refreshCookieProfileSummary() {
        cookieProfileSummary.set(cookieProfileStore.summary())
    }

    private fun refreshYtdlpState() {
        val state = ytdlpUpdateManager.currentState()
        ytdlpVersion.set(state.versionName)
        ytdlpUpdateStatus.set(state.lastResult)
    }

    fun getIsFindVideoByUrl(): ObservableBoolean {
        return isFindVideoByUrl
    }

    fun setIsFindVideoByUrl(isFind: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isFindVideoByUrl.set(isFind)
            sharedPrefHelper.detection.saveIsFindByUrl(isFind)
        }
    }

    fun setIsFilterShortVideos(isFilter: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isFilterShortVideos.set(isFilter)
            sharedPrefHelper.detection.saveIsFilterShortVideos(isFilter)
        }
    }

    fun setShortVideoFilterDurationSeconds(seconds: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val value = seconds.coerceIn(5, 120)
            shortVideoFilterDurationSeconds.set(value)
            sharedPrefHelper.detection.saveShortVideoFilterDurationSeconds(value)
        }
    }

    fun setIsAutoTranslatePages(isAutoTranslate: Boolean) {
        isAutoTranslatePages.set(isAutoTranslate)
        viewModelScope.launch(Dispatchers.IO) {
            sharedPrefHelper.browser.saveIsAutoTranslatePages(isAutoTranslate)
        }
    }

    fun setIsAdBlockingEnabled(isEnabled: Boolean) {
        isAdBlockingEnabled.set(isEnabled)
        viewModelScope.launch(Dispatchers.IO) {
            sharedPrefHelper.browser.setIsAdBlockingEnabled(isEnabled)
        }
    }

    fun setIsCheckIfEveryUrlOnM3u8(isCheck: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isCheckIfEveryRequestOnM3u8.set(isCheck)
            sharedPrefHelper.detection.saveIsCheckEveryOnM3u8(isCheck)
        }
    }

    fun setIsCheckOnAudio(isCheck: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isCheckOnAudio.set(isCheck)
            sharedPrefHelper.detection.saveIsCheckOnAudio(isCheck)
        }
    }

    fun setIsAutoTheme(isChecked: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isAutoDarkMode.set(isChecked)
            sharedPrefHelper.appearance.setIsAutoTheme(isChecked)

            val isDark = sharedPrefHelper.appearance.isDarkMode()
            setIsDarkMode(isDark)
        }
    }

    fun setIsDarkMode(isDark: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isDarkMode.set(isDark)
            delay(300)
            sharedPrefHelper.appearance.setIsDarkMode(isDark)
            setDarkMode(isDark)
        }
    }

    fun setIsAutoPipEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isAutoPipEnabled.set(enabled)
            delay(300)
            sharedPrefHelper.appearance.setIsAutoPipEnabled(enabled)
        }
    }

    fun getIsCheckEveryRequestOnMp4Video(): ObservableBoolean {
        return isCheckEveryRequestOnVideo
    }

    fun setIsCheckEveryRequestOnVideo(isCheck: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isCheckEveryRequestOnVideo.set(isCheck)
            sharedPrefHelper.detection.saveIsCheck(isCheck)
        }
    }

    fun setIsDesktopMode(isDesktop: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            isDesktopMode.set(isDesktop)

            sharedPrefHelper.browser.saveIsDesktop(isDesktop)
        }
    }

    fun getVideoAlertState(): ObservableBoolean {
        return isShowVideoAlert
    }

    fun getVideoButtonState(): ObservableBoolean {
        return isShowVideoActionButton
    }

    fun setShowVideoAlertOn() {
        viewModelScope.launch(Dispatchers.IO) {
            isShowVideoAlert.set(true)

            sharedPrefHelper.detection.setIsShowVideoAlert(true)
        }
    }

    fun setShowVideoAlertOff() {
        viewModelScope.launch(Dispatchers.IO) {
            isShowVideoAlert.set(false)

            sharedPrefHelper.detection.setIsShowVideoAlert(false)
        }
    }

    fun setShowVideoActionButtonOn() {
        viewModelScope.launch(Dispatchers.IO) {
            isShowVideoActionButton.set(true)

            sharedPrefHelper.detection.setIsShowActionButton(true)
        }
    }

    fun setShowVideoActionButtonOff() {
        viewModelScope.launch(Dispatchers.IO) {
            isShowVideoActionButton.set(false)

            sharedPrefHelper.detection.setIsShowActionButton(false)
        }
    }

    fun setIsFirstStart(isFirstStart: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            sharedPrefHelper.appearance.setIsFirstStart(isFirstStart)
        }
    }

    private fun setDarkMode(isDark: Boolean) {
        viewModelScope.launch {
            if (isDark) {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
            } else {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
            }
        }
    }

    fun setM3u8ThreadsCount(progress: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val finalCount = max(1, progress)
            m3u8ThreadsCount.set(finalCount)
            sharedPrefHelper.download.setM3u8DownloaderThreadCount(finalCount)
        }
    }

    fun setRegularThreadsCount(progress: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val finalCount = max(1, progress)
            regularThreadsCount.set(finalCount)
            sharedPrefHelper.download.setRegularDownloaderThreadCount(finalCount)
        }
    }

    fun setMaxConcurrentDownloads(progress: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val finalCount = progress.coerceIn(1, 5)
            maxConcurrentDownloads.set(finalCount)
            sharedPrefHelper.download.setMaxConcurrentDownloads(finalCount)
        }
    }

    fun setDownloadsFolderSdCard() = selectStorage(StorageSelection.PUBLIC)

    fun setDownloadsFolderHidden() = selectStorage(StorageSelection.INTERNAL_PRIVATE)

    fun setDownloadsFolderHiddenSdCard() = selectStorage(StorageSelection.EXTERNAL_PRIVATE)

    private fun StorageSelection.toUiType() = when {
        isPublic -> StorageType.SD
        external -> StorageType.HIDDEN_SD
        else -> StorageType.HIDDEN
    }

    private fun selectStorage(selection: StorageSelection) {
        fileUtil.downloadStorage.select(sharedPrefHelper.download, selection)
        storageType.set(selection.toUiType())
        refreshStorageInfo()
    }

    /** 选择私有目录前先走确认；确认后由 [confirmPrivateStorage] 真正修改。 */
    fun requestDownloadsFolderHidden() {
        confirmPrivateStorageEvent.value = StorageType.HIDDEN
    }

    fun requestDownloadsFolderHiddenSdCard() {
        confirmPrivateStorageEvent.value = StorageType.HIDDEN_SD
    }

    fun confirmPrivateStorage(type: StorageType) {
        when (type) {
            StorageType.SD -> setDownloadsFolderSdCard()
            StorageType.HIDDEN -> setDownloadsFolderHidden()
            StorageType.HIDDEN_SD -> setDownloadsFolderHiddenSdCard()
        }
    }

    fun refreshStorageInfo() {
        viewModelScope.launch(Dispatchers.IO) {
            val path = runCatching { fileUtil.folderDir.absolutePath }.getOrDefault("")
            val summary = runCatching {
                migrationManager.getOverview().privateVideoSummary
            }.getOrDefault(PrivateVideoSummary())
            runOnMain {
                storagePath.set(path)
                privateVideoSummary.set(summary)
            }
        }
    }

    fun movePrivateVideosToPublic() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { migrationManager.movePrivateVideosToSharedDownloads() }
                .onSuccess { result ->
                    runOnMain {
                        privateVideoMoveEvent.value = result
                        refreshStorageInfo()
                    }
                }
                .onFailure { error ->
                    runOnMain {
                        privateVideoMoveFailedEvent.value = error.message ?: ""
                    }
                }
        }
    }

    fun setVideoDetectionThreshold(progress: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val finalResult = max(0, progress)
            videoDetectionThreshold.set(finalResult)
            sharedPrefHelper.detection.setVideoDetectionThreshold(finalResult)
        }
    }
}
