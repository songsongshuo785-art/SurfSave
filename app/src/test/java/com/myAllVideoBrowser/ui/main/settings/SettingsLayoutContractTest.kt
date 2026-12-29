package com.myAllVideoBrowser.ui.main.settings

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.databinding.FragmentSettingsBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsLayoutContractTest {
    @Test
    @Config(qualifiers = "zh-rCN")
    fun chineseRowsAndDurationUseTheActualLayoutAndResources() = checkLayout()

    @Test
    @Config(qualifiers = "en-rUS-night")
    fun englishRowsAndDurationUseTheActualLayoutAndResources() = checkLayout()

    private fun checkLayout() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val binding = FragmentSettingsBinding.inflate(LayoutInflater.from(context))
        try {
            fun search(query: String) = SettingsCatalog.visibility(query, false, false) { id ->
                if (id == R.string.short_video_filter_duration) context.getString(id, 57)
                else context.getString(id)
            }
            val unfiltered = search("")
            for (id in unfiltered.rows.keys) {
                assertNotNull(context.resources.getResourceName(id), binding.root.findViewById<View>(id))
            }
            val duration = search(context.getString(R.string.short_video_filter_duration, 57))
            assertEquals(unfiltered.rows.keys, duration.rows.keys)
            assertTrue(duration.rows.getValue(binding.shortVideoDurationContainer.id))
            assertTrue(duration.rows.getValue(binding.settingsDetectionCard.id))
            val queue = search(context.getString(R.string.max_concurrent_downloads))
            assertTrue(queue.rows.getValue(binding.maxConcurrentDownloadsContainer.id))
            assertTrue(queue.rows.getValue(binding.downloadingAdvancedContainer.id))
            assertTrue(queue.rows.getValue(binding.settingsDownloadingCard.id))
            assertTrue(search("zzz-missing-row-326a").noResults)
        } finally {
            binding.unbind()
        }
    }
}
