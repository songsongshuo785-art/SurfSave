package com.myAllVideoBrowser.util.downloaders

import android.app.Application
import androidx.room.Room
import com.myAllVideoBrowser.data.local.ProgressLocalDataSource
import com.myAllVideoBrowser.data.local.room.AppDatabase
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.repository.DownloadTransition
import com.myAllVideoBrowser.data.repository.ProgressRepositoryImpl
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadExecutionWriterTest {
    private lateinit var db: AppDatabase
    private lateinit var repository: ProgressRepositoryImpl
    private lateinit var writer: DownloadExecutionWriter
    private var clock = 0L
    private val writers = DownloadExecutionWriters()
    private fun current() = requireNotNull(repository.getProgressInfoById("job"))
    private fun open() = DownloadExecutionWriter(repository, current(), "/logs/job") { clock }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = ProgressRepositoryImpl(ProgressLocalDataSource(db.progressDao()))
        repository.saveProgressInfo(
            ProgressInfo(id = "job", videoInfo = VideoInfo(id = "job"), queuePosition = 42)
        )
        assertEquals(1, repository.claimYtDlpExecution("job", "a", 123, "/logs/job"))
        writer = open()
        writers.attach(writer)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun callbacksAreCoalescedAndPauseFlushesTheLatestByteAndFragmentCounts() {
        assertTrue(writer.checkpoint(1, 1_200, live = true))
        repeat(999) {
            clock++
            assertFalse(writer.checkpoint(clock, fragments = it, fragmentCount = 1_200))
        }
        assertEquals(1L, current().progressDownloaded)
        writers.checkpoint(current())
        val saved = current()
        assertEquals(999L, saved.progressDownloaded)
        assertEquals(998, saved.fragmentsDownloaded)
        assertEquals(1_200, saved.fragmentsTotal)
        assertTrue(saved.isLive)
        assertTrue(writer.finish(VideoTaskState.PAUSE, "Paused"))
        assertFalse(writer.checkpoint(1234, force = true))
        assertEquals(42L, current().queuePosition)
    }

    @Test
    fun retryAndPhaseChangesAreImmediateWithoutAnExtraTerminalWrite() {
        assertTrue(writer.checkpoint(10, 50))
        assertFalse(writer.checkpoint(25))
        assertTrue(writer.checkpoint(info = "Retry", force = true))
        assertEquals("Retry", current().infoLine)
        assertEquals(25L, current().progressDownloaded)
        assertTrue(writer.checkpoint(status = VideoTaskState.PREPARE))
        assertEquals(VideoTaskState.PREPARE, current().downloadStatus)
        writer.close()
        assertEquals(0L, current().completedAt)
        assertTrue(open().checkpoint(30))
    }

    @Test
    fun oneSecondBoundaryAndTerminalFlushPreserveQueueColumns() {
        assertTrue(writer.checkpoint(10, 50))
        clock = 999
        assertFalse(writer.checkpoint(24))
        clock++
        assertTrue(writer.checkpoint(25))
        assertFalse(writer.checkpoint(32))
        repository.updateQueuePosition("job", 87)
        assertTrue(writer.finish(VideoTaskState.ERROR, "Failed ?token=private"))
        val row = current()
        assertEquals(32L, row.progressDownloaded)
        assertEquals(87L, row.queuePosition)
        assertEquals(123L, row.startedAt)
        assertFalse(row.lastError.contains("private"))
        assertTrue(row.completedAt > 0)
        assertFalse(writer.finish(VideoTaskState.ERROR, "duplicate"))
    }

    @Test
    fun staleWorkerCannotOvertakeAResumedExecutionOrDetachItsCheckpoint() {
        assertTrue(writer.checkpoint(10, 80))
        assertFalse(writer.checkpoint(30))
        assertEquals(1, repository.transitionExecution(
            "job", "a", DownloadTransition(null, VideoTaskState.PAUSE, "Paused"), ""
        ))
        assertEquals(1, repository.resumeYtDlp("job", 10, "/logs/job"))
        assertEquals(1, repository.claimYtDlpExecution("job", "b", 777, "/logs/job"))
        val next = open()
        val released = requireNotNull(writers.attach(next))
        assertFalse(released.isCompleted)
        writers.detach(writer)
        assertTrue(released.isCompleted)
        assertEquals(null, writers.attach(next))
        writers.detach(writer)
        assertTrue(next.checkpoint(40, 80))
        assertFalse(next.checkpoint(45))
        assertFalse(writer.finish(VideoTaskState.ERROR, "late"))
        assertFalse(writer.beginPublication("/old", "/oldTarget"))
        writers.checkpoint(current())
        assertEquals("b", current().executionToken)
        assertEquals(45L, current().progressDownloaded)
    }

    @Test
    fun cancelOrPauseIntentStopsInFlightCallbacksAndFinalization() {
        val racing = open()
        assertTrue(writer.checkpoint(10, 80))
        assertFalse(writer.checkpoint(20))
        writers.checkpoint(current())
        assertEquals(1, repository.requestYtDlpCancel("job", "a", "a", true, "/logs/job"))
        assertFalse(writer.checkpoint(30, force = true))
        assertFalse(racing.beginPublication("/source", "/target"))
        assertFalse(open().finish(VideoTaskState.ERROR, "late"))
        assertEquals(VideoTaskState.CANCELING, current().downloadStatus)
        assertEquals(20L, current().progressDownloaded)
    }

    @Test
    fun publicationRequiresAnOwnerAndCommitsFinalSizeAndUriTogether() {
        val duplicate = open()
        assertTrue(writer.beginPublication("/source", "/target"))
        assertFalse(duplicate.beginPublication("/other", "/otherTarget"))
        assertFalse(open().finish(VideoTaskState.ERROR, "not owner"))
        assertEquals("/source", current().finalizationSource)
        assertEquals("", current().finalMediaUri)
        assertTrue(writer.finish(VideoTaskState.SUCCESS, "Success", "content://downloads/7", 617))
        assertFalse(writer.finish(VideoTaskState.SUCCESS, "Again", "content://downloads/8", 1))
        val saved = current()
        assertEquals(VideoTaskState.SUCCESS, saved.downloadStatus)
        assertEquals(617L, saved.progressTotal)
        assertEquals(617L, saved.progressDownloaded)
        assertEquals("content://downloads/7", saved.finalMediaUri)
        assertTrue(saved.mediaBindingTrusted)
    }

    @Test
    fun concurrentFinalizationHasOneWinner() {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val owners = List(4) { open() }
            val winners = owners.map { candidate ->
                pool.submit<Boolean> {
                    start.await()
                    candidate.beginPublication("/source", "/target")
                }
            }
            start.countDown()
            assertEquals(1, winners.count { it.get(10, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun movesARealPrivateFileAndRejectsAnotherWriterBeforeTheSecondMove() {
        val context = RuntimeEnvironment.getApplication()
        val root = File(context.filesDir, "writer-" + UUID.randomUUID()).apply { mkdirs() }
        val tmp = File(root, "tmp").apply { mkdirs() }
        val output = File(root, "published").apply { mkdirs() }
        val files = Mockito.spy(FileUtil())
        Mockito.doReturn(tmp).`when`(files).tmpDir
        Mockito.doReturn(output).`when`(files).folderDir
        val publisher = DownloadPublication(context, files, Mockito.mock(DownloadTaskLogger::class.java), "Test")
        try {
            val dir = taskDirectory(tmp, "job").apply { mkdirs() }
            val source = File(dir, "first.mp3").apply { writeBytes("ID3test".toByteArray()) }
            val other = File(dir, "other.mp3").apply { writeBytes("ID3other".toByteArray()) }
            val target = File(output, "first.mp3")
            val duplicate = open()
            val moved = requireNotNull(publisher.publish(writer, source, target, false))
            assertFalse(source.exists())
            assertTrue(target.exists())
            assertEquals(VideoTaskState.FINALIZING, current().downloadStatus)
            assertEquals(null, publisher.publish(duplicate, other, File(output, "other.mp3"), false))
            assertTrue(other.exists())
            assertTrue(writer.finish(VideoTaskState.SUCCESS, "Done", moved.uri, moved.size))
            assertEquals(target.length(), current().progressDownloaded)
            assertEquals(moved.uri, current().finalMediaUri)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun invalidSuccessAndMultiRowCommitsFailClosed() {
        assertThrows(IllegalArgumentException::class.java) {
            writer.finish(VideoTaskState.SUCCESS, "invalid", "content://test/1", 2)
        }
        assertThrows(IllegalStateException::class.java) { 2.accepted() }
        assertTrue(writer.beginPublication("/source", "/target"))
        assertThrows(IllegalArgumentException::class.java) {
            writer.finish(VideoTaskState.SUCCESS, "invalid", "", 0)
        }
        assertTrue(writer.finish(VideoTaskState.ERROR, "Invalid publication"))
        assertEquals("/source", current().finalizationSource)
        assertEquals("", current().finalMediaUri)
    }
}
