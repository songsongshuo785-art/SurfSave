package com.myAllVideoBrowser.util.preferences

import android.app.Application
import android.content.Context
import com.myAllVideoBrowser.util.AppUtil
import com.myAllVideoBrowser.util.DownloadFilenameTemplate
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.storage.StorageSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PreferenceDomainsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val raw get() = context.getSharedPreferences("settings_prefs", Context.MODE_PRIVATE)
    private fun helper() = SharedPrefHelper(context, AppUtil())

    @Before fun reset() {
        raw.edit().clear().commit()
    }

    @Test fun oldKeysAndTheirDefaultsHaveNotChanged() {
        val prefs = helper()
        assertEquals(SharedPrefHelper.SearchEngine.BAIDU, prefs.browser.getSearchEngine())
        assertEquals(2, prefs.getMaxConcurrentDownloads())
        assertEquals(3, prefs.getM3u8DownloaderThreadCount())
        assertEquals(1, prefs.getRegularDownloaderThreadCount())
        assertEquals(40, prefs.detection.getShortVideoFilterDurationSeconds())
        assertEquals(5 * 1024 * 1024, prefs.getVideoDetectionThreshold())
        assertFalse(prefs.appearance.getIsAutoPipEnabled())
        assertTrue(prefs.browser.isAdBlockingEnabled())
        assertTrue(raw.all.isEmpty())
        raw.edit().putInt("VIDEO_DETECTION_TRESHOLD", 20)
            .putString("SEARCH_ENGINE", "google")
            .putBoolean("IS_AUTO_PIP", true)
            .putBoolean("IS_DOH_ON", true)
            .putString("CUSTOM_DNS_URL", "https://dns.test/query")
            .putInt("REGULAR_THREAD_COUNT", 9).commit()
        assertEquals(20, prefs.getVideoDetectionThreshold())
        assertEquals(SharedPrefHelper.SearchEngine.GOOGLE, prefs.getSearchEngine())
        assertTrue(prefs.getIsAutoPipEnabled())
        assertTrue(prefs.network.getIsDohOn())
        assertEquals("https://dns.test/query", prefs.getCustomDnsUrl())
        assertEquals(9, prefs.download.getRegularDownloaderThreadCount())
    }

    @Test fun facadeAndDomainReadersObserveTheSameStoreAcrossRecreation() {
        val prefs = helper()
        prefs.download.setMaxConcurrentDownloads(100)
        prefs.setRegularDownloaderThreadCount(-1)
        prefs.saveShortVideoFilterDurationSeconds(200)
        prefs.saveVideoDetectionButtonPosition(-1f, 2f)
        prefs.browser.saveIsDesktop(true)
        prefs.download.writeStorage(StorageSelection.EXTERNAL_PRIVATE)
        prefs.setDownloadFilenameTemplate(" ")
        prefs.appearance.setIsLockPortrait(false)
        prefs.network.saveSelectedDnsProvider("custom")
        val restored = helper()
        assertEquals(5, restored.getMaxConcurrentDownloads())
        assertEquals(1, restored.download.getRegularDownloaderThreadCount())
        assertEquals(120, restored.detection.getShortVideoFilterDurationSeconds())
        assertEquals(0f to 1f, restored.getVideoDetectionButtonPosition())
        assertTrue(restored.getIsDesktop())
        assertEquals(StorageSelection.EXTERNAL_PRIVATE, restored.readStorage())
        assertEquals(DownloadFilenameTemplate.DEFAULT_TEMPLATE, restored.getDownloadFilenameTemplate())
        assertFalse(restored.getIsLockPortrait())
        assertEquals("custom", restored.getSelectedDnsProvider())
        assertEquals(5, raw.getInt("MAX_CONCURRENT_DOWNLOADS", -1))
        assertTrue(raw.getBoolean("IS_APP_DIR_USE", false))
        assertTrue(raw.getBoolean("IS_EXTERNAL_USE", false))
    }
}
