package com.bydmate.app.assistant.guards

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.data.backup.BackupFixtures
import com.bydmate.app.data.backup.BackupFixtures.count
import com.bydmate.app.data.backup.BackupFixtures.text
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.data.backup.BackupParts
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * TST-12 backup guard (W-19b): a reminder backup actually restores (the reminders table rides
 * the SETTINGS part), and the device-bound `phonelink_secure` pairing store is pinned outside
 * the backup whitelist so no backup or restore can ever carry or overwrite the pairing key.
 *
 * The restore runs the real [BackupManager] merge into a real Room database file (the
 * `BackupManagerPartialRestoreTest` pattern over [BackupFixtures]); only the live database's
 * open helper is mocked, exactly as there, because the manager merges into the file directly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AssistantV3BackupGuardTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val appDatabase = mockk<AppDatabase>(relaxed = true)
    private lateinit var liveDb: File

    private fun manager() =
        BackupManager(context, appDatabase, AppStrings(context), BackupManager.PREFS_FILES, BackupManager.EXCLUDED_PREFS_KEYS)

    @Before
    fun setUp() {
        every { appDatabase.openHelper.writableDatabase } returns mockk<SupportSQLiteDatabase>(relaxed = true)
        every { appDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)", null) } answers { BackupFixtures.checkpointCursor() }
        liveDb = BackupFixtures.createCurrentDb(context, "bydmate.db")
        BackupFixtures.withDb(liveDb) { BackupFixtures.seedCurrent(it, "live", 1L, token = "live-token") }
    }

    private fun <T> live(block: (SQLiteDatabase) -> T): T = BackupFixtures.withDb(liveDb, block)

    /** Current-schema archive bytes trimmed to the SETTINGS part, like a settings-only export. */
    private fun archiveDbBytes(parts: Set<BackupPart>): ByteArray {
        val file = BackupFixtures.createCurrentDb(context, "archive-src.db")
        BackupFixtures.withDb(file) { db ->
            BackupFixtures.seedCurrent(db, "archive", 7L, token = "archive-token")
            BackupParts.RUNTIME_TABLES.forEach { db.execSQL("DELETE FROM `$it`") }
            for (part in BackupPart.entries - parts) {
                BackupParts.tablesOf(part).forEach { db.execSQL("DELETE FROM `$it`") }
                val (where, args) = BackupParts.settingsKeyFilter(part)
                db.delete("settings", where, args)
            }
        }
        return file.readBytes()
    }

    @Test
    fun `settings restore replaces the live reminders with the archived ones`() {
        val zip = BackupFixtures.archive(archiveDbBytes(setOf(BackupPart.SETTINGS)), setOf(BackupPart.SETTINGS))

        manager().restore(zip, setOf(BackupPart.SETTINGS))

        live { db ->
            assertEquals("reminders ride the SETTINGS part", 1, count(db, "reminders"))
            assertEquals("archive reminder", text(db, "SELECT text FROM reminders"))
            assertEquals("archive", text(db, "SELECT source FROM reminders"))
            assertEquals("archive-op", text(db, "SELECT pending_op_key FROM reminders"))
            // Untouched by a settings-only restore: history stays the live one.
            assertEquals("live", text(db, "SELECT source FROM trips"))
        }
    }

    /**
     * TST-8 backup leg over a real export: the earlier-today digests (written from
     * conversations, so they can quote what was said) never travel. The control value in the
     * same `voice` preferences file does, so the scan can see a leak.
     */
    @Test
    fun `a real export carries the voice settings but never the conversation digests`() {
        val sentinel = "SENTINEL-BACKUP-4104"
        context.getSharedPreferences("voice", Context.MODE_PRIVATE).edit()
            .putString(AssistantSettings.KEY_EARLIER_TODAY_DIGESTS, "[{\"answer\":\"$sentinel\"}]")
            .putString("control_setting", "CONTROL-BACKUP-4105")
            .commit()

        val archive = manager().export(setOf(BackupPart.SETTINGS))

        // Inflate every entry (the zip deflates them, so raw bytes would hide a leak).
        val inflated = java.util.zip.ZipFile(archive).use { zip ->
            zip.entries().toList().joinToString("\n") { entry ->
                zip.getInputStream(entry).readBytes().toString(Charsets.ISO_8859_1)
            }
        }
        assertTrue("control: the voice preferences were exported", inflated.contains("CONTROL-BACKUP-4105"))
        assertFalse("the digests travel in the backup", inflated.contains(sentinel))
    }

    @Test
    fun `phonelink_secure is excluded from backup and untouched by restore`() {
        assertEquals("phonelink_secure", LinkPairingStore.PREFS_NAME)
        assertFalse(
            "phonelink_secure must never join the backup prefs whitelist",
            LinkPairingStore.PREFS_NAME in BackupManager.PREFS_FILES,
        )
        assertFalse(
            "phonelink_secure must never join the later-added backup prefs whitelist",
            LinkPairingStore.PREFS_NAME in BackupManager.PREFS_FILES_ADDED_LATER,
        )

        val secure = context.getSharedPreferences(LinkPairingStore.PREFS_NAME, Context.MODE_PRIVATE)
        secure.edit().putString("pairing_key", "SENTINEL-PAIRING-KEY").commit()

        val zip = BackupFixtures.archive(
            archiveDbBytes(setOf(BackupPart.SETTINGS)),
            setOf(BackupPart.SETTINGS),
            prefs = mapOf("voice" to mapOf<String, Any?>("pref" to "archive")),
        )
        manager().restore(zip, setOf(BackupPart.SETTINGS))

        assertEquals(
            "restore must leave the device-bound pairing store untouched",
            "SENTINEL-PAIRING-KEY",
            secure.getString("pairing_key", null),
        )
    }
}
