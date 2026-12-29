package com.myAllVideoBrowser.ui.main.settings

import com.myAllVideoBrowser.R
import java.util.Locale

/** The same descriptors control search, clearing the query and expanding advanced groups. */
internal object SettingsCatalog {
    private data class Terms(val labels: List<Int>, val aliases: List<String> = emptyList())
    private data class Row(val views: List<Int>, val terms: Terms)
    private data class Advanced(val header: Int, val container: Int, val terms: Terms, val rows: List<Row>)
    private data class Group(
        val card: Int, val terms: Terms, val rows: List<Row>, val advanced: Advanced? = null
    )

    data class Visibility(val rows: Map<Int, Boolean>, val noResults: Boolean)

    fun visibility(
        text: String,
        detectionExpanded: Boolean,
        downloadingExpanded: Boolean,
        locale: Locale = Locale.getDefault(),
        label: (Int) -> String
    ): Visibility {
        val query = text.trim().lowercase(locale)
        val searching = query.isNotEmpty()
        fun Terms.matches() = labels.any { label(it).lowercase(locale).contains(query) } ||
            aliases.any { it.lowercase(locale).contains(query) }

        val result = linkedMapOf<Int, Boolean>()
        fun render(rows: List<Row>, groupMatched: Boolean): Boolean {
            var matched = false
            for (row in rows) {
                val visible = groupMatched || row.terms.matches()
                row.views.forEach { result[it] = visible }
                if (visible) matched = true
            }
            return matched
        }

        for (group in groups) {
            val wholeGroup = !searching || group.terms.matches()
            val regular = render(group.rows, wholeGroup)
            val advanced = group.advanced?.let { section ->
                val any = render(section.rows, wholeGroup || section.terms.matches())
                val expanded = if (group.card == R.id.settings_detection_card) detectionExpanded
                    else downloadingExpanded
                result[section.header] = any
                result[section.container] = if (searching) any else expanded
                any
            } ?: false
            result[group.card] = regular || advanced || wholeGroup
        }
        // Compatibility: automatic PiP follows its parent card, with no independent search term.
        result[R.id.is_auto_pip_check_box] = true
        return Visibility(result, groups.none { result[it.card] == true })
    }

    private val groups = listOf(
        Group(
            card = R.id.settings_general_card,
            terms = Terms(listOf(R.string.settings_general, R.string.settings_general_subtitle)),
            rows = listOf(
                Row(listOf(R.id.layout_clear_cookie, R.id.divider_after_clear_cookie),
                    Terms(listOf(R.string.settings_clear_browser_cookies), aliases = listOf("cookies"))),
                Row(listOf(R.id.is_auto_theme_check_box), Terms(listOf(R.string.is_auto_dark), aliases = listOf("theme"))),
                Row(listOf(R.id.is_dark_mode_check_box), Terms(listOf(R.string.dark_mode), aliases = listOf("theme", "night"))),
                Row(listOf(R.id.is_desktop_mode_check_box), Terms(listOf(R.string.desktop_mode), aliases = listOf("desktop"))),
                Row(listOf(R.id.lock_orientation_check_box),
                    Terms(listOf(R.string.lock_screen_orientation_portrait), aliases = listOf("orientation"))),
                Row(listOf(R.id.drm_enabled_check_box), Terms(listOf(R.string.drm_permission_title), aliases = listOf("drm"))),
                Row(listOf(R.id.layout_search_engine),
                    Terms(
                        listOf(
                            R.string.search_engine,
                            R.string.search_engine_bing,
                            R.string.search_engine_duckduckgo,
                            R.string.search_engine_baidu,
                            R.string.search_engine_google
                        )
                    )
                ),
                Row(listOf(R.id.layout_proxy_settings),
                    Terms(listOf(R.string.proxies, R.string.proxies_subtitle), aliases = listOf("proxy", "dns"))),
                Row(listOf(R.id.auto_translate_pages_check_box), Terms(listOf(R.string.auto_translate_pages))),
                Row(listOf(R.id.ad_filter_container),
                    Terms(listOf(R.string.ad_filter_title, R.string.ad_filter_summary), aliases = listOf("ad block", "tracking")))
            )
        ),
        Group(
            card = R.id.settings_detection_card,
            terms = Terms(listOf(R.string.settings_detection, R.string.settings_detection_subtitle)),
            rows = listOf(
                Row(listOf(R.id.show_video_alert_check_box), Terms(listOf(R.string.show_video_found_alert))),
                Row(listOf(R.id.show_video_action_button_check_box), Terms(listOf(R.string.show_action_button))),
                Row(listOf(R.id.find_videos_by_url), Terms(listOf(R.string.find_videos_by_url))),
                Row(listOf(R.id.filter_short_videos, R.id.short_video_duration_container),
                    Terms(listOf(R.string.filter_short_videos, R.string.short_video_filter_duration)))
            ),
            advanced = Advanced(
                header = R.id.detection_advanced_header,
                container = R.id.detection_advanced_container,
                terms = Terms(listOf(R.string.settings_detection_advanced, R.string.settings_show_advanced, R.string.settings_hide_advanced)),
                rows = listOf(
                    Row(listOf(R.id.is_check_every_request_on_mp4), Terms(listOf(R.string.check_every_request_on_video_mp4))),
                    Row(listOf(R.id.is_check_every_request_on_m3u8), Terms(listOf(R.string.check_every_request_on_video_m3u8))),
                    Row(listOf(R.id.is_check_every_request_on_audio), Terms(listOf(R.string.check_every_request_on_audio))),
                    Row(listOf(R.id.is_force_stream_detection), Terms(listOf(R.string.force_stream_detection))),
                    Row(listOf(R.id.is_use_legacy_m3u8_detection), Terms(listOf(R.string.use_legacy_m3u8_detection)))
                )
            )
        ),
        Group(
            card = R.id.settings_downloading_card,
            terms = Terms(listOf(R.string.settings_downloading, R.string.settings_downloading_subtitle)),
            rows = emptyList(),
            advanced = Advanced(
                header = R.id.downloading_advanced_header,
                container = R.id.downloading_advanced_container,
                terms = Terms(listOf(R.string.settings_downloading_advanced, R.string.settings_show_advanced, R.string.settings_hide_advanced)),
                rows = listOf(
                    Row(listOf(R.id.is_force_stream_downloading), Terms(listOf(R.string.force_stream_downloading))),
                    Row(listOf(R.id.is_always_remux_regular_downloads), Terms(listOf(R.string.is_always_remux_regular_downloads))),
                    Row(listOf(R.id.is_remux_only_live_regular_downloads),
                        Terms(listOf(R.string.is_remux_only_live_regular_downloads))),
                    Row(listOf(R.id.is_interrupt_intrecepted_resources),
                        Terms(listOf(R.string.is_interrupt_intrecepted_resources))),
                    Row(listOf(R.id.filename_template_container),
                        Terms(
                            listOf(
                                R.string.filename_template_title,
                                R.string.filename_template_summary
                            ),
                            aliases = listOf("template", "filename")
                        )
                    ),
                    Row(listOf(R.id.ytdlp_update_container),
                        Terms(listOf(R.string.ytdlp_update_title, R.string.ytdlp_update_button), aliases = listOf("yt-dlp"))),
                    Row(listOf(R.id.cookie_profile_container),
                        Terms(
                            listOf(
                                R.string.cookie_profiles_title,
                                R.string.cookie_profiles_import,
                                R.string.cookie_profiles_export
                            ),
                            aliases = listOf("cookie")
                        )
                    ),
                    Row(listOf(R.id.max_concurrent_downloads_container),
                        Terms(listOf(R.string.max_concurrent_downloads), aliases = listOf("concurrent", "queue"))),
                    Row(listOf(R.id.regular_container), Terms(listOf(R.string.regular_threads_count), aliases = listOf("regular"))),
                    Row(listOf(R.id.m3u8_container), Terms(listOf(R.string.m3u8_threads_count), aliases = listOf("m3u8"))),
                    Row(listOf(R.id.video_detection_threshold), Terms(listOf(R.string.video_detection_threshold)))
                )
            )
        ),
        Group(
            card = R.id.settings_storage_card,
            terms = Terms(listOf(
                R.string.downloads_location,
                R.string.settings_storage_subtitle,
                R.string.downloads_folder,
                R.string.hidden_folder,
                R.string.sd_app_folder
            )),
            rows = listOf(
                Row(listOf(R.id.layout_open_download_folder),
                    Terms(
                        listOf(
                            R.string.settings_open_download_folder,
                            R.string.settings_open_download_folder_subtitle
                        ),
                        aliases = listOf("folder")
                    )
                ),
                Row(listOf(R.id.layout_migration_center),
                    Terms(
                        listOf(
                            R.string.migration_center_title,
                            R.string.migration_center_subtitle,
                            R.string.migration_center_import_button,
                            R.string.migration_center_export_button,
                            R.string.migration_center_bridge_title,
                            R.string.migration_center_new_title
                        ),
                        aliases = listOf("migration", "backup", "import", "export", "legacy")
                    )
                )
            )
        )
    )
}
