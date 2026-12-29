package com.myAllVideoBrowser.util.downloaders

import android.app.Application
import android.net.Uri
import com.myAllVideoBrowser.data.local.room.entity.ProgressInfo
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadRecoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val context = RuntimeEnvironment.getApplication()
    private val files = Mockito.mock(FileUtil::class.java)
    private val logger = Mockito.mock(DownloadTaskLogger::class.java)
    private fun task(state: Int = VideoTaskState.DOWNLOADING) = ProgressInfo(
        id = "current", videoInfo = VideoInfo(id = "current", isRegularDownload = true),
        executionToken = "b", downloadStatus = state
    )
    private fun recovery(query: (String) -> List<Set<String>> = { emptyList() }) =
        DownloadRecovery(context, files, logger, query)

    @Test
    fun activeTagsDistinguishCurrentOldAndUnknownWork() {
        val current = setOf("worker", DownloadWorkReference.executionTag("b"))
        val old = setOf("worker", DownloadWorkReference.executionTag("a"))
        val legacy = setOf("worker")
        assertEquals(ExecutionPresence.CURRENT, executionPresence("b", listOf(old, current)))
        assertEquals(ExecutionPresence.UNKNOWN, executionPresence("b", listOf(legacy, old)))
        assertEquals(ExecutionPresence.UNKNOWN, executionPresence("", listOf(old)))
        assertEquals(ExecutionPresence.ABSENT, executionPresence("b", listOf(old)))
        assertEquals(ExecutionPresence.ABSENT, executionPresence("b", emptyList()))
    }

    @Test
    fun queryFailuresAndActiveLocalMergesLeaveTasksUntouched() {
        assertNull(recovery { throw IOException("work database") }.inspect(task()))
        assertNull(recovery { listOf(setOf("legacy")) }.inspect(task()))
        assertNull(recovery { name ->
            if (name == "current") emptyList() else listOf(setOf("merge"))
        }.inspect(task()))
        assertNull(recovery().inspect(task().copy(id = "other")))
        Mockito.verifyNoInteractions(files)
    }

    @Test
    fun onlyOrphansWithoutConflictingFilesResume() {
        val tmp = folder.newFolder("tmp")
        Mockito.`when`(files.tmpDir).thenReturn(tmp)
        val recovery = recovery()
        assertEquals(VideoTaskState.PENDING, recovery.inspect(task())?.status)
        assertEquals(VideoTaskState.PAUSE, recovery.inspect(task().copy(queuedForLater = true))?.status)
        assertEquals(VideoTaskState.CANCELED, recovery.inspect(task(VideoTaskState.CANCELING))?.status)
        assertEquals(VideoTaskState.ERROR, recovery.inspect(task().copy(finalMediaUri = "content://x"))?.status)
        assertTrue(File(tmp, "current").createNewFile())
        assertEquals(VideoTaskState.ERROR, recovery.inspect(task())?.status)
    }

    @Test
    fun publicationCanBeRecoveredOnlyFromAValidatedTargetWithoutSource() {
        val tmp = folder.newFolder("tmp")
        val output = folder.newFolder("published")
        val target = File(output, "video.mp3").apply { writeBytes("ID3sample".toByteArray()) }
        val source = File(taskDirectory(tmp, "current").apply { mkdirs() }, "input.mp3")
        val uri = Uri.fromFile(target)
        Mockito.`when`(files.tmpDir).thenReturn(tmp)
        Mockito.`when`(files.folderDir).thenReturn(output)
        Mockito.`when`(files.resolveMediaUri(context, target)).thenReturn(uri)
        Mockito.`when`(files.getContentLength(context, uri)).thenReturn(target.length())
        val finalizing = task(VideoTaskState.FINALIZING).copy(
            finalizationSource = source.absolutePath, finalizationTarget = target.absolutePath
        )
        val recovery = recovery()
        val saved = requireNotNull(recovery.inspect(finalizing))
        assertEquals(VideoTaskState.SUCCESS, saved.status)
        assertEquals(uri.toString(), saved.finalUri)
        assertEquals(target.length(), saved.finalSize)
        assertEquals(VideoTaskState.ERROR, recovery.inspect(finalizing.copy(executionToken = ""))?.status)
        assertEquals(VideoTaskState.ERROR, recovery.inspect(finalizing.copy(finalizationSource = target.path))?.status)
        assertTrue(source.createNewFile())
        assertEquals(VideoTaskState.ERROR, recovery.inspect(finalizing)?.status)
        assertTrue(source.delete())
        target.writeBytes(byteArrayOf())
        assertEquals(VideoTaskState.ERROR, recovery.inspect(finalizing)?.status)
    }

    @Test
    fun cleanupStaysUnderTheTaskDirectory() {
        val tmp = folder.newFolder("tmp")
        val publicFile = folder.newFile("public.mp4")
        val other = folder.newFolder("tmp", "other")
        val dir = taskDirectory(tmp, "current").apply { mkdirs() }
        val file = File(dir, "temp.mp4").apply { createNewFile() }
        assertFalse(clearTaskDirectory(tmp, "current", publicFile))
        assertTrue(file.exists())
        listOf("", "..", "nested/other", "../other", "nested\\other").forEach {
            assertThrows(IllegalArgumentException::class.java) { taskDirectory(tmp, it) }
        }
        assertTrue(clearTaskDirectory(tmp, "current", file))
        assertTrue(publicFile.exists())
        assertTrue(other.exists())
        assertFalse(dir.exists())
    }
}
