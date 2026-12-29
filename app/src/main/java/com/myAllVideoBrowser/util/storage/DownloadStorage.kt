package com.myAllVideoBrowser.util.storage

/** All four persisted flag combinations are valid, including the old internal (false, false). */
data class StorageSelection(val external: Boolean, val appDirectory: Boolean) {
    val isPublic get() = external && !appDirectory

    companion object {
        val PUBLIC = StorageSelection(external = true, appDirectory = false)
        val EXTERNAL_PRIVATE = StorageSelection(external = true, appDirectory = true)
        val INTERNAL_PRIVATE = StorageSelection(external = false, appDirectory = true)
    }
}

interface StoragePreferences {
    fun readStorage(): StorageSelection
    fun writeStorage(selection: StorageSelection)
}

internal interface DownloadStorage {
    val selection: StorageSelection
    fun restore(preferences: StoragePreferences)
    fun select(preferences: StoragePreferences, value: StorageSelection)
}

/** One process-wide instance is shared by the existing no-argument FileUtil constructors. */
internal class DownloadStorageState : DownloadStorage {
    data class Snapshot(val initialized: Boolean = false, val mode: StorageSelection = StorageSelection.PUBLIC)

    @Volatile
    var snapshot = Snapshot()
        private set

    override val selection: StorageSelection
        get() {
            val current = snapshot
            if (!current.initialized) throw Error("File Util Not Initialized")
            return current.mode
        }

    @Synchronized
    override fun restore(preferences: StoragePreferences) {
        snapshot = Snapshot(true, preferences.readStorage())
    }

    @Synchronized
    override fun select(preferences: StoragePreferences, value: StorageSelection) {
        preferences.writeStorage(value)
        snapshot = Snapshot(true, value)
    }

    @Synchronized
    fun updateLegacy(change: (Snapshot) -> Snapshot) {
        snapshot = change(snapshot)
    }
}
