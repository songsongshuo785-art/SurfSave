package com.myAllVideoBrowser.util.storage

import android.content.Context
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FileUtil.Companion.LEGACY_FOLDER_NAME
import com.myAllVideoBrowser.util.FileUtil.Companion.LEGACY_TMP_DATA_FOLDER_NAME
import com.myAllVideoBrowser.util.storage.StoragePaths.getNamedTmpDataDir
import com.myAllVideoBrowser.util.storage.StoragePaths.getPrivateDownloadsDir
import com.myAllVideoBrowser.util.storage.StoragePaths.getPrivateNamedDir
import com.myAllVideoBrowser.util.storage.StoragePaths.getTmpDataDir
import java.io.File
import java.security.MessageDigest

/** Historical private files and partial downloads. Verify the copy before removing its source. */
internal object PrivateDirectoryMigration {
    fun migrateLegacyPrivateStorage(context: Context) {
        migratePrivateDirectory(
            legacy = getPrivateNamedDir(context, isExternal = true, folderName = LEGACY_FOLDER_NAME),
            current = getPrivateDownloadsDir(context, isExternal = true)
        )
        migratePrivateDirectory(
            legacy = getPrivateNamedDir(context, isExternal = false, folderName = LEGACY_FOLDER_NAME),
            current = getPrivateDownloadsDir(context, isExternal = false)
        )
        migratePrivateDirectory(
            legacy = getNamedTmpDataDir(context, isExternal = true, folderName = LEGACY_TMP_DATA_FOLDER_NAME),
            current = getTmpDataDir(context, isExternal = true)
        )
        migratePrivateDirectory(
            legacy = getNamedTmpDataDir(context, isExternal = false, folderName = LEGACY_TMP_DATA_FOLDER_NAME),
            current = getTmpDataDir(context, isExternal = false)
        )
    }

    val move: (File, File) -> Boolean = { source, target -> source.renameTo(target) }
    val copy: (File, File) -> Boolean = { source, target ->
        source.copyRecursively(
            target,
            overwrite = false,
            onError = { _, _ -> kotlin.io.OnErrorAction.TERMINATE }
        )
    }

    internal fun migratePrivateDirectory(
        legacy: File,
        current: File,
        moveOperation: (File, File) -> Boolean = move,
        copyOperation: (File, File) -> Boolean = copy
    ) {
        if (!legacy.exists() || legacy.absolutePath == current.absolutePath) {
            return
        }

        if (!current.exists() && moveOperation(legacy, current)) {
            AppLogger.d("Migrated private directory ${legacy.absolutePath} -> ${current.absolutePath}")
            return
        }

        if (!current.exists() && !current.mkdirs()) {
            AppLogger.e("Failed to create migrated directory ${current.absolutePath}")
            return
        }

        legacy.listFiles()?.forEach { source ->
            val target = File(current, source.name)
            if (target.exists()) {
                AppLogger.w(
                    "Migration target already exists; preserving source ${source.absolutePath}"
                )
                return@forEach
            }

            val moved = runCatching { moveOperation(source, target) }
                .getOrElse { error ->
                    AppLogger.e("Failed to move ${source.absolutePath}: ${error.message}")
                    false
                }
            if (moved) {
                return@forEach
            }

            val copied = runCatching { copyOperation(source, target) }
                .getOrElse { error ->
                    AppLogger.e("Failed to copy ${source.absolutePath}: ${error.message}")
                    false
                }
            val verified = copied && copiedTreeMatches(source, target)
            if (!verified) {
                if (target.exists() && !target.deleteRecursively()) {
                    AppLogger.e("Failed to clean incomplete migration target ${target.absolutePath}")
                }
                AppLogger.e("Migration copy verification failed for ${source.absolutePath}")
                return@forEach
            }

            if (!source.deleteRecursively() || source.exists()) {
                AppLogger.w(
                    "Verified migration target but could not fully remove source ${source.absolutePath}"
                )
            }
        }

        legacy.listFiles()?.takeIf { it.isEmpty() }?.let {
            legacy.delete()
        }
    }

    private fun copiedTreeMatches(source: File, target: File): Boolean {
        return runCatching {
            when {
                source.isFile -> target.isFile && filesHaveSameContent(source, target)
                source.isDirectory -> {
                    if (!target.isDirectory) return@runCatching false
                    val sourceChildren = source.listFiles() ?: return@runCatching false
                    val targetChildren = target.listFiles() ?: return@runCatching false
                    val targetByName = targetChildren.associateBy { it.name }
                    sourceChildren.size == targetChildren.size && sourceChildren.all { child ->
                        val copiedChild = targetByName[child.name] ?: return@all false
                        copiedTreeMatches(child, copiedChild)
                    }
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun filesHaveSameContent(source: File, target: File): Boolean {
        if (source.length() != target.length()) return false
        return fileDigest(source).contentEquals(fileDigest(target))
    }

    private fun fileDigest(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        file.inputStream().buffered().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }
}
