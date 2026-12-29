package com.myAllVideoBrowser.util.downloaders

import android.app.Application
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import com.myAllVideoBrowser.DLApplication
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.repository.ProgressRepository
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.SharedPrefHelper
import com.myAllVideoBrowser.util.downloaders.custom_downloader.CustomRegularDownloaderWorker
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.Constants
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.DownloaderActions
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.SuperXDownloaderWorker
import com.myAllVideoBrowser.util.downloaders.youtubedl_downloader.YoutubeDlDownloader
import com.myAllVideoBrowser.util.downloaders.youtubedl_downloader.YoutubeDlDownloaderWorker
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DownloadWorkerEntryTest {
    @get:Rule val folder = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val id = "download"
    private val token = "current"

    private fun parameters(input: Data): WorkerParameters {
        val params = Mockito.mock(WorkerParameters::class.java)
        Mockito.`when`(params.inputData).thenReturn(input)
        Mockito.`when`(params.workerContext).thenReturn(Dispatchers.IO)
        return params
    }

    @Test fun allWorkersIgnoreStaleReferencesBeforeCreatingAnyEngineResources() = runBlocking {
        val input = DownloadWorkReference.create(id, "old")
            .putString(Constants.ACTION_KEY, DownloaderActions.DOWNLOAD)
            .putString(Constants.EXECUTION_KEY, YoutubeDlDownloader.executionKey(id, "old"))
            .build()
        val repository = Mockito.mock(ProgressRepository::class.java)
        Mockito.`when`(repository.getProgressInfoById(id)).thenReturn(
            ProgressInfo(id = id, executionToken = token, videoInfo = VideoInfo(),
                downloadStatus = VideoTaskState.PREPARE)
        )
        val workers = listOf(
            CustomRegularDownloaderWorker(app, parameters(input)),
            SuperXDownloaderWorker(app, parameters(input)),
            YoutubeDlDownloaderWorker(app, parameters(input))
        )
        for (worker in workers) {
            worker.progressRepository = repository
            assertEquals(Result.success(), withTimeout(10_000) { worker.doWork() })
            assertNull(worker.execution)
        }
        verify(repository, times(3)).getProgressInfoById(id)
        verifyNoMoreInteractions(repository)
    }

    @Test fun missingActionsTerminateInsteadOfWaitingForCallbacks() = runBlocking {
        for (worker in listOf(
            CustomRegularDownloaderWorker(app, parameters(Data.EMPTY)),
            SuperXDownloaderWorker(app, parameters(Data.EMPTY)),
            YoutubeDlDownloaderWorker(app, parameters(Data.EMPTY))
        )) {
            assertEquals(Result.failure(), withTimeout(10_000) { worker.doWork() })
        }
    }

    @Test fun delayedSnapshotCannotDisplaceAnAlreadyRunningReplacement() = checkHandoff(stale = true)

    @Test fun resumedTaskWaitsForPreviousExitAndChecksOwnershipAgain() = checkHandoff(stale = false)

    private fun checkHandoff(stale: Boolean) = runBlocking {
        val initial = ProgressInfo(id = id, executionToken = token, logPath = "local",
            downloadStatus = VideoTaskState.DOWNLOADING,
            videoInfo = VideoInfo(id = id, isRegularDownload = true))
        val replacement = initial.copy(executionToken = "replacement")
        val running = if (stale) replacement else initial
        val next = if (stale) initial else replacement
        val repository = Mockito.mock(ProgressRepository::class.java)
        var latest = if (stale) running else next
        var firstRead = true
        Mockito.`when`(repository.getProgressInfoById(id)).thenAnswer {
            if (firstRead) next.also { firstRead = false } else latest
        }
        val queue = DownloadQueueManager(
            Mockito.mock(DLApplication::class.java), repository, Mockito.mock(SharedPrefHelper::class.java),
            Mockito.mock(FileUtil::class.java), Mockito.mock(DownloadEngineRouter::class.java),
            Mockito.mock(DownloadTaskLogger::class.java)
        )
        val owner = DownloadExecutionWriter(repository, running, running.logPath)
        queue.writers.attach(owner)
        val input = Data.Builder().putString(Constants.TASK_ID_KEY, id)
            .putString(Constants.EXECUTION_TOKEN_KEY, next.executionToken).build()
        fun newWorker() = CustomRegularDownloaderWorker(app, parameters(input)).apply {
            progressRepository = repository
            downloadQueueManager = queue
        }
        val worker = newWorker()
        val contender = async(start = CoroutineStart.UNDISPATCHED) {
            worker.restoreExecution(DownloaderActions.RESUME)
        }
        if (!stale) {
            assertFalse(contender.isCompleted)
            val canceled = async(start = CoroutineStart.UNDISPATCHED) {
                newWorker().restoreExecution(DownloaderActions.RESUME)
            }
            canceled.cancelAndJoin()
            assertTrue(queue.writers.owns(running))
            latest = replacement.copy(downloadStatus = VideoTaskState.PAUSE)
            queue.writers.detach(owner)
        }
        assertFalse(withTimeout(5_000) { contender.await() })
        assertNull(worker.execution)
        if (stale) {
            assertTrue(queue.writers.owns(running))
            queue.writers.detach(owner)
        } else {
            latest = replacement
            assertTrue(worker.restoreExecution(DownloaderActions.RESUME))
            queue.writers.detach(owner)
            assertTrue(queue.writers.owns(replacement))
            worker.releaseExecution()
        }
        assertFalse(queue.writers.owns(replacement))
    }

    @Test fun acceptedPauseWritesOnlyTheCurrentDirectoryFlag() = checkPause(replaced = false)

    @Test fun staleControlAfterRestoreCannotPauseAReplacement() = checkPause(replaced = true)

    private fun checkPause(replaced: Boolean) = runBlocking {
        val current = ProgressInfo(
            id = id, executionToken = token, downloadStatus = VideoTaskState.PAUSE,
            videoInfo = VideoInfo(title = "local", ext = "mp4", isDetectedBySuperX = true)
        )
        val input = DownloadWorkReference.control(current, DownloaderActions.PAUSE).build()
        val repository = Mockito.mock(ProgressRepository::class.java)
        val afterRestore = if (replaced) current.copy(
            downloadStatus = VideoTaskState.DOWNLOADING, executionToken = "replacement"
        ) else current
        Mockito.`when`(repository.getProgressInfoById(id)).thenReturn(current, afterRestore)
        val files = Mockito.mock(FileUtil::class.java)
        Mockito.`when`(files.tmpDir).thenReturn(folder.root)
        val queue = DownloadQueueManager(
            Mockito.mock(DLApplication::class.java), repository, Mockito.mock(SharedPrefHelper::class.java), files,
            Mockito.mock(DownloadEngineRouter::class.java), Mockito.mock(DownloadTaskLogger::class.java)
        )
        val worker = SuperXDownloaderWorker(app, parameters(input)).apply {
            progressRepository = repository
            fileUtil = files
            downloadQueueManager = queue
        }
        assertEquals(Result.success(), withTimeout(10_000) { worker.doWork() })
        val directory = taskDirectory(folder.root, id)
        if (replaced) assertFalse(directory.exists())
        else assertTrue(directory.resolve("pause").isFile)
        assertFalse(queue.writers.owns(afterRestore))
        verify(repository, times(2)).getProgressInfoById(id)
        verifyNoMoreInteractions(repository)
    }
}
