package com.myAllVideoBrowser.ui.main.settings

import com.myAllVideoBrowser.R
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsCatalogTest {
    private fun visible(
        query: String, detection: Boolean = false, downloading: Boolean = false
    ) = SettingsCatalog.visibility(query, detection, downloading, Locale.US) { id ->
        when (id) {
            R.string.settings_general -> "General"
            R.string.settings_detection -> "Detection section"
            R.string.settings_downloading -> "Download section"
            R.string.settings_detection_advanced -> "高级检测"
            R.string.settings_show_advanced -> "展开高级"
            R.string.short_video_filter_duration -> "时长 42 秒"
            R.string.search_engine_google -> "Google"
            else -> "未匹配"
        }
    }

    @Test
    fun clearingShowsAllRowsAndRestoresTheUsersAdvancedChoices() {
        val collapsed = visible("  ")
        assertFalse(collapsed.noResults)
        assertEquals(43, collapsed.rows.size)
        assertEquals(
            setOf(R.id.detection_advanced_container, R.id.downloading_advanced_container),
            collapsed.rows.filterValues { !it }.keys
        )
        assertTrue(visible("queue").rows.getValue(R.id.downloading_advanced_container))
        val restored = visible("", detection = true)
        assertTrue(restored.rows.getValue(R.id.detection_advanced_container))
        assertFalse(restored.rows.getValue(R.id.downloading_advanced_container))
    }

    @Test
    fun aliasesMatchTheSameCardsAndRespectCaseAndWhitespace() {
        val queue = visible("  QuEue ")
        assertTrue(queue.rows.getValue(R.id.max_concurrent_downloads_container))
        assertTrue(queue.rows.getValue(R.id.settings_downloading_card))
        assertFalse(queue.rows.getValue(R.id.settings_general_card))
        assertFalse(queue.rows.getValue(R.id.settings_storage_card))
        assertTrue(visible("google").rows.getValue(R.id.layout_search_engine))
        assertTrue(visible("dns").rows.getValue(R.id.layout_proxy_settings))
        assertTrue(visible("backup").rows.getValue(R.id.layout_migration_center))
        val cookie = visible("cookie")
        assertTrue(cookie.rows.getValue(R.id.layout_clear_cookie))
        assertTrue(cookie.rows.getValue(R.id.divider_after_clear_cookie))
        assertTrue(cookie.rows.getValue(R.id.cookie_profile_container))
    }

    @Test
    fun sectionAndAdvancedTitlesIncludeTheirGroupsWithoutExpandingOtherCards() {
        val detection = visible("Detection section").rows
        assertTrue(detection.getValue(R.id.filter_short_videos))
        assertTrue(detection.getValue(R.id.is_check_every_request_on_audio))
        assertFalse(detection.getValue(R.id.settings_general_card))
        val advanced = visible("高级检测").rows
        assertTrue(advanced.getValue(R.id.detection_advanced_header))
        assertFalse(advanced.getValue(R.id.filter_short_videos))
        assertFalse(advanced.getValue(R.id.downloading_advanced_header))
        val both = visible("展开高级").rows
        assertTrue(both.getValue(R.id.detection_advanced_container))
        assertTrue(both.getValue(R.id.downloading_advanced_container))
    }

    @Test
    fun dynamicDurationControlsAndNoResultsAreDerivedFromTheSameRows() {
        val filter = visible("42 秒").rows
        assertTrue(filter.getValue(R.id.filter_short_videos))
        assertTrue(filter.getValue(R.id.short_video_duration_container))
        val nothing = visible("no such row", detection = true, downloading = true)
        assertTrue(nothing.noResults)
        assertTrue(nothing.rows.filterValues { it }.keys == setOf(R.id.is_auto_pip_check_box))
        assertFalse(nothing.rows.getValue(R.id.settings_general_card))
    }
}
