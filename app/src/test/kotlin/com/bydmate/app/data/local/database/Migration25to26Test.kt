package com.bydmate.app.data.local.database

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.di.AppModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Migration 25 -> 26 (Section 4.5.7, P10-T1): the `reminders` table is created with the columns
 * and indexes of `ReminderEntity`, and pre-existing v25 data survives untouched. Follows
 * [Migration24to25Test]; the full chain from v5 is covered by [FullMigrationChainTest].
 *
 * Logic verified: `AppModule.MIGRATION_25_26` DDL and the v26 schema validation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class Migration25to26Test {

    private val dbName = "migration-test-25-26.db"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java
    )

    @Test
    fun `25 to 26 keeps existing data and creates the reminders table with its indexes`() {
        helper.createDatabase(dbName, 25).use { old ->
            old.execSQL("INSERT INTO settings (key, value) VALUES ('home_tariff', '0.25')")
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 26, true, AppModule.MIGRATION_25_26)

        migrated.query("SELECT value FROM settings WHERE key = 'home_tariff'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("0.25", c.getString(0))
        }
        migrated.query("SELECT COUNT(*) FROM reminders").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        migrated.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'reminders' ORDER BY name"
        ).use { c ->
            val indexes = mutableListOf<String>()
            while (c.moveToNext()) indexes += c.getString(0)
            assertEquals(
                listOf(
                    "index_reminders_calendar_event_id",
                    "index_reminders_kind",
                    "index_reminders_state",
                ),
                indexes,
            )
        }
        migrated.close()
    }

    @Test
    fun `25 to 26 reminders accepts a full row and reads it back`() {
        val rowDbName = "migration-test-25-26-row.db"
        helper.createDatabase(rowDbName, 25).use { }

        val migrated = helper.runMigrationsAndValidate(rowDbName, 26, true, AppModule.MIGRATION_25_26)

        migrated.execSQL(
            "INSERT INTO reminders (text, source, kind, place_id, lat, lon, label, radius_m, value, " +
                "at_ms, rrule, days_mask, repeat, state, armed, pending_delivery, created_at, " +
                "updated_at, last_fired_at, fired_count, calendar_event_id, pending_calendar, " +
                "snooze_until_ms, pending_op_key) VALUES ('Invented text', 'invented source', " +
                "'time', 3, 52.09, 5.12, 'home', 400, 20, 1798000000000, 'FREQ=DAILY', 31, " +
                "'daily', 'active', 1, 0, 1797000000000, 1797000000001, NULL, 0, 'evt-9', 0, " +
                "NULL, 'op-key-1')"
        )
        migrated.query(
            "SELECT text, kind, lat, repeat, state, calendar_event_id, pending_op_key " +
                "FROM reminders WHERE calendar_event_id = 'evt-9'"
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Invented text", c.getString(0))
            assertEquals("time", c.getString(1))
            assertEquals(52.09, c.getDouble(2), 1e-9)
            assertEquals("daily", c.getString(3))
            assertEquals("active", c.getString(4))
            assertEquals("evt-9", c.getString(5))
            assertEquals("op-key-1", c.getString(6))
        }
        migrated.close()
    }
}
