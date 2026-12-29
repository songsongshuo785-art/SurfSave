package com.myAllVideoBrowser.util.storage

import android.app.Application
import android.content.Context
import com.myAllVideoBrowser.util.AppUtil
import com.myAllVideoBrowser.util.ContextUtils
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.SharedPrefHelper
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DownloadStorageTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val raw get() = context.getSharedPreferences(SharedPrefHelper.PREF_KEY, Context.MODE_PRIVATE)
    private val prefs get() = SharedPrefHelper(context, AppUtil())

    @Before fun setup() {
        ContextUtils.initApplicationContext(context)
        raw.edit().clear().commit()
    }

    @After fun cleanup() {
        raw.edit().clear().commit()
    }

    @Test fun freshPreferencesUseExistingDefaults() {
        assertEquals(StorageSelection(FileUtil.isExternalStorageWritable(), false), prefs.readStorage())
        assertTrue(raw.all.isEmpty())
    }

    @Test fun everyHistoricalFlagCombinationRestoresWithoutRewritingTheKeys() {
        for (external in listOf(true, false)) for (appDirectory in listOf(true, false)) {
            raw.edit().putBoolean("IS_EXTERNAL_USE", external)
                .putBoolean("IS_APP_DIR_USE", appDirectory).commit()
            val state = DownloadStorageState()
            state.restore(prefs)
            val files = FileUtil(state)
            val expected = when {
                !external -> File(context.filesDir, "SurfSave")
                appDirectory -> File(context.getExternalFilesDir(null), "SurfSave")
                else -> files.publicDownloadsDir
            }
            assertEquals(expected, files.folderDir)
            assertEquals(StorageSelection(external, appDirectory), state.selection)
            assertEquals(2, raw.all.size)
        }
    }

    @Test fun aSettingChangeAndRollbackRestoreWholeModesWithoutGlobalInterference() {
        val a = DownloadStorageState()
        val b = DownloadStorageState()
        val files = FileUtil(a)
        assertThrows(Error::class.java) { files.folderDir }
        assertThrows(Error::class.java) { files.tmpDir }
        a.select(prefs, StorageSelection.PUBLIC)
        b.restore(prefs)
        a.select(prefs, StorageSelection.INTERNAL_PRIVATE)
        assertEquals(StorageSelection.PUBLIC, b.selection)
        assertEquals(StorageSelection.INTERNAL_PRIVATE, a.selection)
        assertEquals(false, raw.getBoolean("IS_EXTERNAL_USE", true))
        assertEquals(true, raw.getBoolean("IS_APP_DIR_USE", false))
        prefs.writeStorage(StorageSelection.EXTERNAL_PRIVATE)
        a.restore(prefs)
        assertEquals(StorageSelection.EXTERNAL_PRIVATE, a.selection)
        assertEquals(StorageSelection.PUBLIC, b.selection)
    }

    @Test fun rejectedWriteDoesNotPublishAnUncommittedChoice() {
        val state = DownloadStorageState()
        state.select(prefs, StorageSelection.INTERNAL_PRIVATE)
        val unavailable = object : StoragePreferences {
            override fun readStorage() = throw IllegalStateException()
            override fun writeStorage(selection: StorageSelection) = throw IllegalStateException()
        }
        assertThrows(IllegalStateException::class.java) { state.select(unavailable, StorageSelection.PUBLIC) }
        assertThrows(IllegalStateException::class.java) { state.restore(unavailable) }
        assertEquals(StorageSelection.INTERNAL_PRIVATE, state.selection)
    }
}
