package com.myAllVideoBrowser.util.preferences

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.myAllVideoBrowser.util.AppUtil

    private const val IS_FIRST_START = "IS_FIRST_START"
    private const val IS_DARK_MODE = "IS_DARK_MODE"
    private const val IS_AUTO_PIP = "IS_AUTO_PIP"
    private const val IS_LOCK_PORTRAIT = "IS_LOCK_PORTRAIT"
    private const val IS_AUTO_THEME = "IS_AUTO_THEME"

internal class AppearancePreferences(
    private val sharedPreferences: SharedPreferences,
    private val context: Context,
    private val appUtil: AppUtil
) {
    fun getIsFirstStart(): Boolean {
        return sharedPreferences.getBoolean(IS_FIRST_START, true)
    }

    fun setIsFirstStart(isFirstStart: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_FIRST_START, isFirstStart)
        }
    }

    fun isDarkMode(): Boolean {
        val isNightMode = appUtil.getSystemDefaultThemeIsDark(context)

        if (isAutoTheme()) {
            return isNightMode
        }

        return sharedPreferences.getBoolean(
            IS_DARK_MODE,
            true
        )
    }

    fun isAutoTheme(): Boolean {
        return sharedPreferences.getBoolean(IS_AUTO_THEME, false)
    }

    fun setIsAutoTheme(isAuto: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_AUTO_THEME, isAuto)
        }
    }

    fun setIsDarkMode(isDarkMode: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_DARK_MODE, isDarkMode)
        }
    }

    fun getIsAutoPipEnabled(): Boolean {
        return sharedPreferences.getBoolean(IS_AUTO_PIP, false)
    }

    fun setIsAutoPipEnabled(enabled: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_AUTO_PIP, enabled)
        }
    }

    fun getIsLockPortrait(): Boolean {
        return sharedPreferences.getBoolean(IS_LOCK_PORTRAIT, true)
    }

    fun setIsLockPortrait(isLock: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_LOCK_PORTRAIT, isLock)
        }
    }
}
