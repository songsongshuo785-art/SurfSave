package com.myAllVideoBrowser.data.local.room

import android.app.Application
import android.content.ContentValues
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.myAllVideoBrowser.di.module.MIGRATION_5_6
import com.myAllVideoBrowser.di.module.MIGRATION_6_7
import com.myAllVideoBrowser.di.module.MIGRATION_7_8
import com.myAllVideoBrowser.di.module.MIGRATION_8_9
import com.myAllVideoBrowser.di.module.MIGRATION_9_10
import com.myAllVideoBrowser.di.module.MIGRATION_10_11
import com.myAllVideoBrowser.di.module.MIGRATION_11_12
import com.myAllVideoBrowser.di.module.MIGRATION_12_13
import com.myAllVideoBrowser.di.module.MIGRATION_13_14
import com.myAllVideoBrowser.util.downloaders.DownloadEngineKind
import com.myAllVideoBrowser.util.downloaders.DownloadFingerprint
import com.myAllVideoBrowser.util.downloaders.DownloadWorkReference
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.Constants
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader.DownloaderActions
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Open genuine exported table definitions with the application's migrations and generated DAO. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class StoredDownloadUpgradeTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val id = "saved-task"
    private val media = "https://media.example/file.mp4"
    private val page = "https://page.example/watch"
    private val urls = """[{"url":"$media","method":"GET","headers":{}}]"""
    private val formats = """{"formats":[{"formatId":"direct","ext":"mp4","url":"$media"}]}"""
    private val legacy = """
        {"id":"$id","title":"Saved","ext":"mp4","urls":$urls,"original_url":"$page",
         "isRegular":true,"formats":$formats,"thumbnail":"","duration":42}
    """.trimIndent()

    @Test fun fromFiveThroughMissingSixAndSeven() = checkUpgrade(5)
    @Test fun fromEight() = checkUpgrade(8)
    @Test fun fromNinePreservesProgressDuringFingerprintBackfill() = checkUpgrade(9)
    @Test fun fromTen() = checkUpgrade(10)
    @Test fun fromElevenThroughMissingTwelve() = checkUpgrade(11)
    @Test fun fromThirteenAddsBindingDefaults() = checkUpgrade(13)
    @Test fun fromFourteenRetainsExplicitUntrustedBindings() = checkUpgrade(14)

    private fun open(name: String) = Room.databaseBuilder(context, AppDatabase::class.java, name)
        .addMigrations(
            MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10,
            MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14
        ).allowMainThreadQueries().build()

    private fun withDatabase(name: String, block: (AppDatabase) -> Unit) {
        val db = open(name)
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private fun checkUpgrade(version: Int) {
        val name = "stored-download-$version-${UUID.randomUUID()}.db"
        val input = DownloadWorkReference.create(id, "after-restart")
            .putString(Constants.ACTION_KEY, DownloaderActions.RESUME).build()
        try {
            createLegacy(name, version)
            withDatabase(name) { db ->
                val row = requireNotNull(db.progressDao().getProgressInfoById(id))
                assertEquals(14, db.openHelper.readableDatabase.version)
                val video = db.videoDao().getAllVideos().single()
                assertFalse(video.isDetectedBySuperX)
                assertFalse(video.isLive)
                // The legacy payload lacks a format row ID. Each decode supplies a new UUID.
                val selected = video.formats.formats.single()
                val restored = row.videoInfo.formats.formats.single()
                assertTrue(selected.id.isNotBlank() && restored.id.isNotBlank())
                assertEquals("direct", restored.formatId)
                assertEquals(selected, restored.copy(id = selected.id))
                assertEquals(video, row.videoInfo.copy(formats = video.formats))
                assertEquals(DownloadFingerprint.fromVideoInfo(video), DownloadFingerprint.fromVideoInfo(row.videoInfo))
                assertEquals(page, video.originalUrl)
                assertEquals(media, video.downloadUrls.single().url)
                assertEquals(media, video.formats.formats.single().url)
                assertEquals(321L, row.progressDownloaded)
                assertEquals(654L, row.progressTotal)
                assertEquals(VideoTaskState.PENDING, row.downloadStatus)
                assertEquals(if (version >= 10) "saved" else DownloadFingerprint.fromVideoInfo(video),
                    row.downloadFingerprint)
                assertTrue(row.downloadFingerprint.isNotBlank())
                assertEquals("", row.finalMediaUri)
                assertEquals(version < 14, row.mediaBindingTrusted)
                assertNull(DownloadWorkReference.restore(input, row, DownloadEngineKind.REGULAR))
                if (version >= 11) {
                    val file = db.browserFileDownloadDao().getAll().single()
                    assertEquals(91L, file.downloadManagerId)
                    assertEquals(if (version >= 13) "saved-agent" else "", file.userAgent)
                    assertEquals(version < 14, file.systemBindingTrusted)
                    assertEquals("Files/retained.bin", file.relativePath)
                }
                assertEquals(1, db.progressDao().claimYtDlpExecution(id, "after-restart", 11L, "local"))
            }
            withDatabase(name) { db ->
                val row = requireNotNull(db.progressDao().getProgressInfoById(id))
                val stale = DownloadWorkReference.create(id, "previous-execution")
                    .putString(Constants.ACTION_KEY, DownloaderActions.RESUME).build()
                assertNull(DownloadWorkReference.restore(stale, row, DownloadEngineKind.REGULAR))
                assertNull(DownloadWorkReference.restore(input, row, DownloadEngineKind.SUPERX))
                val payload = requireNotNull(DownloadWorkReference.restore(input, row, DownloadEngineKind.REGULAR))
                assertEquals(media, payload.url)
                assertEquals("Saved.mp4", payload.fileName)
                assertEquals(321L, row.progressDownloaded)
                assertTrue(payload.headers.keys.none {
                    it.equals("Cookie", true) || it.equals("Authorization", true)
                })
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun createLegacy(name: String, version: Int) {
        val relative = "schemas/com.myAllVideoBrowser.data.local.room.AppDatabase/$version.json"
        val here = File(requireNotNull(System.getProperty("user.dir")))
        val file = generateSequence(here) { it.parentFile }.take(5)
            .flatMap { sequenceOf(it.resolve(relative), it.resolve("app/$relative")) }
            .first(File::isFile)
        val exported = JSONObject(file.readText(Charsets.UTF_8)).getJSONObject("database")
        assertEquals(version, exported.getInt("version"))
        val callback = object : SupportSQLiteOpenHelper.Callback(version) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                val tables = exported.getJSONArray("entities")
                for (i in 0 until tables.length()) {
                    val entity = tables.getJSONObject(i)
                    val table = entity.getString("tableName")
                    fun execute(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", table))
                    execute(entity.getString("createSql"))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) execute(indices.getJSONObject(j).getString("createSql"))
                }
                val setup = exported.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                insertRows(db, version)
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                error("Only Room may upgrade the test database")
            }
        }
        val config = SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(callback).build()
        FrameworkSQLiteOpenHelperFactory().create(config).use { assertEquals(version, it.writableDatabase.version) }
    }

    private fun insertRows(db: SupportSQLiteDatabase, version: Int) {
        db.execSQL(
            """INSERT INTO VideoInfo (id,downloadUrls,title,ext,thumbnail,duration,originalUrl,formats,isRegular)
                VALUES (?,?,'Saved','mp4','',42,?,?,1)""",
            arrayOf(id, urls, page, formats)
        )
        val progress = ContentValues().apply {
            put("id", id)
            put("downloadId", 81L)
            put("videoInfo", legacy)
            put("bytesDownloaded", 321)
            put("bytesTotal", 654)
            put("progressDownloaded", 321L)
            put("progressTotal", 654L)
            put("downloadStatus", VideoTaskState.PENDING)
            put("isLive", 0)
            put("isM3u8", 0)
            put("fragmentsDownloaded", 0)
            put("fragmentsTotal", 0)
            put("infoLine", "Queued")
            put("progress", 49)
            put("progressSize", "321/654")
            put("downloadStatusFormatted", "pending")
            if (version >= 10) put("downloadFingerprint", "saved")
            if (version >= 14) put("mediaBindingTrusted", 0)
        }
        assertTrue(db.insert("ProgressInfo", 0, progress) > 0)
        if (version < 11) return
        val file = ContentValues().apply {
            put("downloadManagerId", 91L)
            put("url", "https://assets.example/retained.bin")
            put("sourcePageUrl", page)
            put("fileName", "retained.bin")
            put("mimeType", "application/octet-stream")
            put("expectedSize", 13L)
            put("downloadedBytes", 10L)
            put("totalBytes", 13L)
            put("status", 1)
            put("createdAt", 7L)
            put("completedAt", 0L)
            put("localUri", "")
            put("relativePath", "Files/retained.bin")
            put("failureReason", 0)
            if (version >= 13) put("userAgent", "saved-agent")
            if (version >= 14) put("systemBindingTrusted", 0)
        }
        assertTrue(db.insert("BrowserFileDownload", 0, file) > 0)
    }
}
