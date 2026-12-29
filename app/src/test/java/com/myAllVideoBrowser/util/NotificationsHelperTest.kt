package com.myAllVideoBrowser.util

import android.app.Application
import android.app.PendingIntent
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.di.module.UtilModule
import com.myAllVideoBrowser.ui.main.home.MainActivity
import com.myAllVideoBrowser.util.downloaders.NotificationReceiver
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.youtubedl_downloader.YoutubeDlDownloaderWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NotificationsHelperTest {
    private val context: Application
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun errorNotificationShowsRetryAction() {
        val notification = helper()
            .createNotificationBuilder(task(VideoTaskState.ERROR))
            .second
            .build()

        val actionTitles = notification.actions.map { it.title.toString() }
        assertTrue(actionTitles.contains(context.getString(R.string.progress_menu_retry)))
    }

    @Test
    fun pausedNotificationKeepsResumeAction() {
        val notification = helper()
            .createNotificationBuilder(task(VideoTaskState.PAUSE))
            .second
            .build()

        val actionTitles = notification.actions.map { it.title.toString() }
        assertTrue(actionTitles.contains(context.getString(R.string.progress_menu_resume)))
    }

    @Test
    fun successfulDownloadKeepsWatchAndOpenAsSeparateActions() {
        val completed = task(VideoTaskState.SUCCESS).apply { fileName = "folder/video.mp4" }
        val notification = helper().createNotificationBuilder(completed).second.build()
        val watch = shadowOf(notification.contentIntent)
        val open = shadowOf(notification.actions.first().actionIntent)
        val taskId = completed.mId
        assertEquals(notification.contentIntent, notification.actions.last().actionIntent)
        assertEquals(31 * taskId.hashCode() + "watch".hashCode(), watch.requestCode)
        assertEquals(31 * taskId.hashCode() + "open-true-false".hashCode(), open.requestCode)
        for (action in listOf(watch, open)) {
            assertTrue(action.isActivity)
            assertEquals(PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, action.flags)
            assertEquals(MainActivity::class.java.name, action.savedIntent.component?.className)
            assertEquals(taskId, action.savedIntent.getStringExtra(NotificationReceiver.TASK_ID))
            assertTrue(action.savedIntent.getBooleanExtra(YoutubeDlDownloaderWorker.IS_FINISHED_DOWNLOAD_ACTION_KEY, false))
        }
        assertEquals(
            "video.mp4",
            watch.savedIntent.getStringExtra(YoutubeDlDownloaderWorker.DOWNLOAD_FILENAME_KEY)
        )
        assertFalse(open.savedIntent.hasExtra(YoutubeDlDownloaderWorker.DOWNLOAD_FILENAME_KEY))
        assertFalse(open.savedIntent.getBooleanExtra(YoutubeDlDownloaderWorker.IS_FINISHED_DOWNLOAD_ACTION_ERROR_KEY, true))
    }

    @Test
    fun failedTasksNeverShareTheirPendingIntent() {
        val helper = helper()
        val task = task(VideoTaskState.ERROR)
        val first = helper.createNotificationBuilder(task).second.build().contentIntent
        val second = helper.createNotificationBuilder(task.apply { mId = "other" }).second.build().contentIntent
        assertNotEquals(first, second)
        val open = shadowOf(second)
        assertEquals(31 * "other".hashCode() + "open-true-true".hashCode(), open.requestCode)
        assertEquals("other", open.savedIntent.getStringExtra(NotificationReceiver.TASK_ID))
        assertTrue(open.savedIntent.getBooleanExtra(YoutubeDlDownloaderWorker.IS_FINISHED_DOWNLOAD_ACTION_ERROR_KEY, false))
    }

    private fun helper() = NotificationsHelper(context, UtilModule().provideNotificationIntentFactory())

    private fun task(state: Int) = VideoTaskItem("https://example.com/video.mp4").apply {
        mId = "notification-task-$state"
        fileName = "video.mp4"
        taskState = state
        errorMessage = "failed"
    }
}
