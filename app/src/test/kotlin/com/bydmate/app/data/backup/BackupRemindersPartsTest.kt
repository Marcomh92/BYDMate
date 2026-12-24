package com.bydmate.app.data.backup

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The `reminders` backup part (Section 4.5.7, P10-T1): reminders travel only with the settings
 * part, a settings archive keeps every reminder row field-for-field (including the phone
 * `calendar_event_id` and the `pending_op_key` the restore rule verifies and pushes by), and a
 * tables archive empties the reminders table like the other settings tables.
 *
 * Logic verified: `BackupParts` membership and `BackupManager.export` trimming through
 * `BackupDatabaseFiles.trimmedCopy`, using the real Room v26 schema from [BackupFixtures].
 * The restore-side rule (verified against the phone at the next link connection, never
 * re-pushed) is covered by the reminder engine suite.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BackupRemindersPartsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val appDatabase = mockk<AppDatabase>(relaxed = true)
    private val supportDb = mockk<SupportSQLiteDatabase>(relaxed = true)

    private fun manager() = BackupManager(context, appDatabase, AppStrings(context), listOf("automation"))

    @Before
    fun setUp() {
        every { appDatabase.openHelper.writableDatabase } returns supportDb
        every { appDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)", null) } answers {
            BackupFixtures.checkpointCursor(busy = 0)
        }
        val liveDb = BackupFixtures.createCurrentDb(context, "bydmate.db")
        BackupFixtures.withDb(liveDb) { db ->
            BackupFixtures.seedCurrent(db, "live", 1L)
            seedReminders(db)
        }
    }

    private fun seedReminders(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL(
            "INSERT INTO reminders (text, source, kind, at_ms, rrule, days_mask, repeat, state, " +
                "armed, pending_delivery, fired_count, " +
                "created_at, updated_at, calendar_event_id, pending_calendar, pending_op_key) VALUES " +
                "('Invented time text', 'invented utterance', 'time', 1798000000000, 'FREQ=DAILY', " +
                "0, 'daily', 'active', 0, 0, 0, 1797000000000, 1797000000000, 'evt-9', 0, 'op-key-9')"
        )
        db.execSQL(
            "INSERT INTO reminders (text, source, kind, lat, lon, label, radius_m, days_mask, " +
                "repeat, state, armed, pending_delivery, fired_count, " +
                "created_at, updated_at, pending_calendar, pending_op_key) VALUES " +
                "('Invented place text', 'invented utterance', 'arrive', 52.09, 5.12, 'home', " +
                "400, 0, 'once', 'active', 1, 0, 0, 1797000001000, 1797000001000, 0, 'op-key-10')"
        )
        db.execSQL(
            "INSERT INTO reminders (text, source, kind, at_ms, days_mask, repeat, state, " +
                "armed, pending_delivery, fired_count, " +
                "created_at, updated_at, pending_calendar, pending_op_key) VALUES " +
                "('Invented car-only text', 'invented utterance', 'time', 1798100000000, 0, " +
                "'once', 'active', 0, 0, 0, 1797000002000, 1797000002000, 1, 'op-key-11')"
        )
    }

    @Test
    fun `reminders belongs only to the settings part`() {
        assertTrue("reminders" in BackupParts.SETTINGS_TABLES)
        assertTrue("reminders" !in BackupParts.TABLES_TABLES)
        assertTrue("reminders" !in BackupParts.RUNTIME_TABLES)
        assertEquals(listOf("reminders"), BackupParts.tablesOf(BackupPart.SETTINGS).filter { it == "reminders" })
    }

    @Test
    fun `settings archive keeps every reminder row with its calendar link and op key`() {
        val zip = manager().export(setOf(BackupPart.SETTINGS))

        val partDb = BackupFixtures.openEntryDb(zip, "bydmate.part.db", tmp.root)
        BackupFixtures.withDb(partDb) { db ->
            assertEquals(4, BackupFixtures.count(db, "reminders"))
            assertEquals(
                "evt-9",
                BackupFixtures.text(db, "SELECT calendar_event_id FROM reminders WHERE text = 'Invented time text'"),
            )
            assertEquals(
                "op-key-11",
                BackupFixtures.text(db, "SELECT pending_op_key FROM reminders WHERE text = 'Invented car-only text'"),
            )
            assertEquals(
                "1",
                BackupFixtures.text(db, "SELECT pending_calendar FROM reminders WHERE pending_op_key = 'op-key-11'"),
            )
            // The trips history does not travel with the settings part.
            assertEquals(0, BackupFixtures.count(db, "trips"))
        }
    }

    @Test
    fun `tables archive empties the reminders table`() {
        val zip = manager().export(setOf(BackupPart.TABLES))

        val partDb = BackupFixtures.openEntryDb(zip, "bydmate.part.db", tmp.root)
        BackupFixtures.withDb(partDb) { db ->
            assertEquals(0, BackupFixtures.count(db, "reminders"))
            assertEquals(1, BackupFixtures.count(db, "trips"))
        }
    }
}
