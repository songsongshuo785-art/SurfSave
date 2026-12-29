package com.myAllVideoBrowser.ui.main.home.browser

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import com.myAllVideoBrowser.ui.main.home.browser.webTab.WebTab
import com.myAllVideoBrowser.util.AppUtil
import com.myAllVideoBrowser.util.ContextUtils
import com.myAllVideoBrowser.util.SharedPrefHelper
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BrowserSessionMapperTest {
    private val application: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = application.getSharedPreferences("settings_prefs", Context.MODE_PRIVATE)
    private fun model() = BrowserViewModel(SharedPrefHelper(application, AppUtil()))

    @Before
    fun prepare() {
        ContextUtils.initApplicationContext(application)
        prefs.edit().clear().commit()
    }

    @Test
    fun restoresLegacySessionWithoutPersistingHomeOrEphemeralTabs() {
        prefs.edit()
            .putString("BROWSER_SESSION_TABS", """
                [
                  {"id":"legacy","url":"https://example.org","title":"Saved","faviconBase64":null,"thumbnailPath":"thumb.jpg"},
                  {"id":"local","url":"about:blank"}
                ]
            """.trimIndent())
            .putInt("BROWSER_SESSION_CURRENT_INDEX", 8)
            .commit()
        val restored = model().apply { start() }
        val tabs = restored.tabs.get().orEmpty()
        assertEquals(2, tabs.size)
        assertSame(WebTab.HOME_TAB, tabs.first())
        assertEquals("legacy", tabs.last().id)
        assertEquals("Saved", tabs.last().getTitle())
        assertEquals("thumb.jpg", tabs.last().getPageThumbnailPath())
        assertNull(tabs.last().getFavicon())
        assertEquals(1, restored.currentTab.get())
        restored.persistSession()
        assertEquals(1, JSONArray(prefs.getString("BROWSER_SESSION_TABS", "")!!).length())
        assertEquals(1, prefs.getInt("BROWSER_SESSION_CURRENT_INDEX", -1))
    }

    @Test
    fun retainsAllStoredFieldsAndRecreatesTabFromPreferences() {
        val icon = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val original = WebTab("https://example.org/media", "Page", icon, pageThumbnailPath = "capture.jpg", id = "tab")
        val live = model()
        live.tabs.set(listOf(WebTab.HOME_TAB, original, WebTab("file:///tmp/local", null)))
        live.currentTab.set(1)
        live.persistSession()

        val payload = JSONArray(prefs.getString("BROWSER_SESSION_TABS", "")!!)
        assertEquals(1, payload.length())
        assertEquals(
            setOf("id", "url", "title", "faviconBase64", "thumbnailPath"),
            payload.getJSONObject(0).keys().asSequence().toSet()
        )
        val copy = model().apply { start() }
        val restored = copy.tabs.get().orEmpty().last()
        assertEquals(1, copy.currentTab.get())
        assertEquals(original.id, restored.id)
        assertEquals(original.getUrl(), restored.getUrl())
        assertEquals(original.getTitle(), restored.getTitle())
        assertNotNull(restored.getFavicon())
        assertEquals(original.getPageThumbnailPath(), restored.getPageThumbnailPath())
        assertNull(restored.getPageThumbnail())
    }

    @Test
    fun negativeSelectionIsPersistedAsHome() {
        val browser = model()
        browser.currentTab.set(-9)
        browser.persistSession()
        assertEquals(HOME_TAB_INDEX, prefs.getInt("BROWSER_SESSION_CURRENT_INDEX", -1))
        assertEquals("[]", prefs.getString("BROWSER_SESSION_TABS", null))
    }
}
