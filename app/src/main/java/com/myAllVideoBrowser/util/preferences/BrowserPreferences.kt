package com.myAllVideoBrowser.util.preferences

import android.content.SharedPreferences
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.myAllVideoBrowser.data.local.model.BrowserSessionTab
import com.myAllVideoBrowser.util.SharedPrefHelper.Companion.DEFAULT_SEARCH_ENGINE
import com.myAllVideoBrowser.util.SharedPrefHelper.SearchEngine
import com.myAllVideoBrowser.util.UrlInputNormalizer

    private const val IS_DESKTOP = "IS_DESKTOP"
    private const val IS_DRM_ENABLED = "IS_DRM_ENABLED"
    private const val IS_AUTO_TRANSLATE_PAGES = "IS_AUTO_TRANSLATE_PAGES"
    private const val IS_AD_BLOCKING_ENABLED = "IS_AD_BLOCKING_ENABLED"
    private const val BROWSER_SESSION_TABS = "BROWSER_SESSION_TABS"
    private const val BROWSER_SESSION_CURRENT_INDEX = "BROWSER_SESSION_CURRENT_INDEX"
    private const val SEARCH_ENGINE = "SEARCH_ENGINE"
    private const val HOME_DEFAULT_SITES_MIGRATED = "HOME_DEFAULT_SITES_MIGRATED"

internal class BrowserPreferences(
    private val sharedPreferences: SharedPreferences,
    private val gson: Gson
) {
    fun saveIsDesktop(isDesktop: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_DESKTOP, isDesktop)
        }
    }

    fun getIsDesktop(): Boolean {
        return sharedPreferences.getBoolean(IS_DESKTOP, false)
    }

    fun saveIsAutoTranslatePages(isAutoTranslate: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_AUTO_TRANSLATE_PAGES, isAutoTranslate)
        }
    }

    fun isAutoTranslatePages(): Boolean {
        return sharedPreferences.getBoolean(IS_AUTO_TRANSLATE_PAGES, false)
    }

    fun setIsAdBlockingEnabled(isEnabled: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_AD_BLOCKING_ENABLED, isEnabled)
        }
    }

    fun isAdBlockingEnabled(): Boolean {
        return sharedPreferences.getBoolean(IS_AD_BLOCKING_ENABLED, true)
    }

    fun getIsDrmEnabled(): Boolean {
        return sharedPreferences.getBoolean(IS_DRM_ENABLED, false)
    }

    fun setIsDrmEnabled(isEnabled: Boolean) {
        sharedPreferences.edit { putBoolean(IS_DRM_ENABLED, isEnabled) }
    }

    fun getSavedBrowserSessionTabs(): List<BrowserSessionTab> {
        val raw = sharedPreferences.getString(BROWSER_SESSION_TABS, null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<BrowserSessionTab>>() {}.type
            gson.fromJson<List<BrowserSessionTab>>(raw, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    fun saveBrowserSessionTabs(tabs: List<BrowserSessionTab>, currentIndex: Int) {
        sharedPreferences.edit {
            putString(BROWSER_SESSION_TABS, gson.toJson(tabs))
            putInt(BROWSER_SESSION_CURRENT_INDEX, currentIndex)
        }
    }

    fun restoreBrowserSessionCurrentIndex(): Int {
        return sharedPreferences.getInt(BROWSER_SESSION_CURRENT_INDEX, 0)
            .coerceAtLeast(0)
    }

    fun setSearchEngine(engine: SearchEngine) {
        sharedPreferences.edit {
            putString(SEARCH_ENGINE, engine.prefValue)
        }
    }

    fun getSearchEngine(): SearchEngine {
        val stored = sharedPreferences.getString(SEARCH_ENGINE, DEFAULT_SEARCH_ENGINE.prefValue)
        return SearchEngine.entries.firstOrNull { it.prefValue == stored } ?: DEFAULT_SEARCH_ENGINE
    }

    fun getSearchUrlPattern(): String {
        return UrlInputNormalizer.searchUrlPatternForEngine(getSearchEngine().prefValue)
    }

    fun hasMigratedHomeDefaultSites(): Boolean {
        return sharedPreferences.getBoolean(HOME_DEFAULT_SITES_MIGRATED, false)
    }

    fun setHasMigratedHomeDefaultSites(hasMigrated: Boolean) {
        sharedPreferences.edit {
            putBoolean(HOME_DEFAULT_SITES_MIGRATED, hasMigrated)
        }
    }
}
