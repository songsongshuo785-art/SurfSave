package com.myAllVideoBrowser.util.preferences

import android.content.SharedPreferences
import androidx.core.content.edit

    private const val IS_FIND_BY_URL = "IS_FIND_BY_URL"
    private const val IS_FILTER_SHORT_VIDEOS = "IS_FILTER_SHORT_VIDEOS"
    private const val IS_CHECK_EVERY_REQUEST = "IS_CHECK_EVERY_REQUEST"
    private const val IS_SHOW_VIDEO_ALERT = "IS_SHOW_VIDEO_ALERT"
    private const val IS_SHOW_VIDEO_ACTION_BUTTON = "IS_SHOW_VIDEO_ACTION_BUTTON"
    private const val VIDEO_DETECTION_THRESHOLD = "VIDEO_DETECTION_TRESHOLD"
    private const val IS_CHECK_EVERY_ON_M3U8 = "IS_CHECK_EVERY_ON_M3U8"
    private const val IS_CHECK_ON_AUDIO = "IS_CHECK_ON_AUDIO"
    private const val IS_FORCE_STREAM_DETECTION = "IS_FORCE_STREAM_DETECTION"
    private const val IS_USE_LEGACY_M3U8_DETECTION = "IS_USE_LEGACY_M3U8_DETECTION"
    private const val SHORT_VIDEO_FILTER_DURATION_SECONDS =
        "SHORT_VIDEO_FILTER_DURATION_SECONDS"
    private const val VIDEO_DETECTION_BUTTON_X_RATIO = "VIDEO_DETECTION_BUTTON_X_RATIO"
    private const val VIDEO_DETECTION_BUTTON_Y_RATIO = "VIDEO_DETECTION_BUTTON_Y_RATIO"

internal class DetectionPreferences(
    private val sharedPreferences: SharedPreferences
) {
    fun saveIsFindByUrl(isFind: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_FIND_BY_URL, isFind)
        }
    }

    fun isFindVideoByUrl(): Boolean {
        return sharedPreferences.getBoolean(IS_FIND_BY_URL, true)
    }

    fun saveIsFilterShortVideos(isFilter: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_FILTER_SHORT_VIDEOS, isFilter)
        }
    }

    fun isFilterShortVideos(): Boolean {
        return sharedPreferences.getBoolean(IS_FILTER_SHORT_VIDEOS, true)
    }

    fun saveShortVideoFilterDurationSeconds(seconds: Int) {
        sharedPreferences.edit {
            putInt(SHORT_VIDEO_FILTER_DURATION_SECONDS, seconds.coerceIn(5, 120))
        }
    }

    fun getShortVideoFilterDurationSeconds(): Int {
        return sharedPreferences.getInt(SHORT_VIDEO_FILTER_DURATION_SECONDS, 40)
            .coerceIn(5, 120)
    }

    fun saveIsCheck(isCheck: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_CHECK_EVERY_REQUEST, isCheck)
        }
    }

    fun isCheckEveryRequestOnVideo(): Boolean {
        return sharedPreferences.getBoolean(IS_CHECK_EVERY_REQUEST, true)
    }

    fun isShowVideoAlert(): Boolean {
        return sharedPreferences.getBoolean(IS_SHOW_VIDEO_ALERT, true)
    }

    fun setIsShowVideoAlert(isShow: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_SHOW_VIDEO_ALERT, isShow)
        }
    }

    fun isShowActionButton(): Boolean {
        return sharedPreferences.getBoolean(IS_SHOW_VIDEO_ACTION_BUTTON, true)
    }

    fun setIsShowActionButton(isShow: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_SHOW_VIDEO_ACTION_BUTTON, isShow)
        }
    }

    fun getVideoDetectionThreshold(): Int {
        return sharedPreferences.getInt(VIDEO_DETECTION_THRESHOLD, 5 * 1024 * 1024)
    }

    fun setVideoDetectionThreshold(count: Int) {
        sharedPreferences.edit {
            putInt(VIDEO_DETECTION_THRESHOLD, count)
        }
    }

    fun getIsCheckEveryOnM3u8(): Boolean {
        return sharedPreferences.getBoolean(IS_CHECK_EVERY_ON_M3U8, true)
    }

    fun saveIsCheckEveryOnM3u8(isCheck: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_CHECK_EVERY_ON_M3U8, isCheck)
        }
    }

    fun getIsCheckOnAudio(): Boolean {
        return sharedPreferences.getBoolean(IS_CHECK_ON_AUDIO, false)
    }

    fun saveIsCheckOnAudio(isCheck: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_CHECK_ON_AUDIO, isCheck)
        }
    }

    fun getIsForceStreamDetection(): Boolean {
        return sharedPreferences.getBoolean(IS_FORCE_STREAM_DETECTION, false)
    }

    fun setIsForceStreamDetection(isForce: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_FORCE_STREAM_DETECTION, isForce)
        }
    }

    fun getIsUseLegacyM3u8Detection(): Boolean {
        return sharedPreferences.getBoolean(IS_USE_LEGACY_M3U8_DETECTION, false)
    }

    fun setIsUseLegacyM3u8Detection(isUse: Boolean) {
        sharedPreferences.edit {
            putBoolean(IS_USE_LEGACY_M3U8_DETECTION, isUse)
        }
    }

    fun saveVideoDetectionButtonPosition(xRatio: Float, yRatio: Float) {
        sharedPreferences.edit {
            putFloat(VIDEO_DETECTION_BUTTON_X_RATIO, xRatio.coerceIn(0f, 1f))
            putFloat(VIDEO_DETECTION_BUTTON_Y_RATIO, yRatio.coerceIn(0f, 1f))
        }
    }

    fun getVideoDetectionButtonPosition(): Pair<Float, Float>? {
        if (!sharedPreferences.contains(VIDEO_DETECTION_BUTTON_X_RATIO) ||
            !sharedPreferences.contains(VIDEO_DETECTION_BUTTON_Y_RATIO)
        ) {
            return null
        }

        return sharedPreferences.getFloat(VIDEO_DETECTION_BUTTON_X_RATIO, 1f).coerceIn(0f, 1f) to
            sharedPreferences.getFloat(VIDEO_DETECTION_BUTTON_Y_RATIO, 1f).coerceIn(0f, 1f)
    }
}
