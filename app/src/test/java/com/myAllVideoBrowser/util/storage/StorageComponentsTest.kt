package com.myAllVideoBrowser.util.storage

import android.app.Application
import android.net.Uri
import com.myAllVideoBrowser.util.FileUtil
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StorageComponentsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun state(mode: StorageSelection) = DownloadStorageState().apply {
        updateLegacy { DownloadStorageState.Snapshot(true, mode) }
    }

    @Test
    fun privateAndTemporaryPathsRetainBothLegacyFlagCombinations() {
        for (external in listOf(true, false)) {
            for (appDirectory in listOf(true, false)) {
                val mode = StorageSelection(external, appDirectory)
                val directories = DownloadDirectories(state(mode)) { context }
                val root = if (external) context.getExternalFilesDir(null) else context.filesDir
                val destination = if (mode.isPublic) StoragePaths.publicDownloadsDir
                    else File(root, FileUtil.FOLDER_NAME)
                assertEquals(destination, directories.folderDir)
                assertEquals(File(root, FileUtil.TMP_DATA_FOLDER_NAME), directories.tmpDir)
                assertTrue(directories.tmpDir.isDirectory)
            }
        }
    }

    @Test
    fun preparingTheDirectoryKeepsOneSnapshotEvenWhenThePreferenceChanges() {
        val selected = state(StorageSelection.INTERNAL_PRIVATE)
        var reads = 0
        val alternating = object : DownloadStorage by selected {
            override val selection: StorageSelection
                get() = if (reads++ == 0) StorageSelection.INTERNAL_PRIVATE else StorageSelection.PUBLIC
        }
        val directories = DownloadDirectories(alternating) { context }
        assertTrue(directories.ensureDownloadDestination())
        assertEquals(1, reads)
        assertTrue(File(context.filesDir, FileUtil.FOLDER_NAME).isDirectory)
        assertEquals(StoragePaths.publicDownloadsDir, directories.folderDir)
    }

    @Test
    fun privateCopyRenameAndDeleteKeepTheOriginalAndDoNotChangeTheContainer() {
        val root = File(context.filesDir, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            val source = File(root, "original.mp3").apply { writeBytes("ID3media".toByteArray()) }
            val target = File(root, "folder")
            val files = FileUtil(state(StorageSelection.INTERNAL_PRIVATE))
            val copied = files.copyMediaToPrivateDir(context, Uri.fromFile(source), target, "copy.mp3")
            assertTrue(copied.reason, copied.ok)
            val uri = requireNotNull(copied.uri)
            assertEquals(source.length(), MediaUriAccess.getContentLength(context, uri))
            assertEquals(FileUtil.UriExistence.Exists, MediaUriAccess.uriExistence(context, uri))
            val renamed = files.renameMedia(context, uri, "renamed.wav")
            assertTrue(renamed.toString(), renamed is FileUtil.RenameMediaResult.Success)
            val expected = File(target, "renamed.mp3")
            assertTrue(expected.isFile)
            assertEquals(FileUtil.UriExistence.NotFound, MediaUriAccess.uriExistence(context, uri))
            assertEquals(FileUtil.DeleteMediaResult.Success, files.deleteMedia(context, Uri.fromFile(expected)))
            assertFalse(expected.exists())
            assertTrue(source.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun renameCannotCreateAMissingSourceOrOverwriteAnExistingTarget() {
        val root = File(context.filesDir, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            val missing = File(root, "absent.mp3")
            val output = File(root, "existing.mp3")
            assertFalse(MediaFileOperations.renameWithLock(missing, output))
            assertFalse(missing.exists())
            assertFalse(output.exists())
            missing.writeBytes(byteArrayOf(1))
            output.writeBytes(byteArrayOf(2))
            assertFalse(MediaFileOperations.renameWithLock(missing, output))
            assertEquals(1, missing.readBytes().single().toInt())
            assertEquals(2, output.readBytes().single().toInt())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unsupportedUrisCannotBeReportedAsDeletedOrMissing() {
        val uri = Uri.parse("unsupported://provider/item")
        assertTrue(MediaUriAccess.uriExistence(context, uri) is FileUtil.UriExistence.Unknown)
        assertFalse(MediaUriAccess.isUriDefinitelyAbsent(context, uri))
        assertFalse(MediaUriAccess.isFileApiSupportedByUri(context, uri))
    }
}
