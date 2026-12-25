package com.bydmate.app.data.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.util.AppStrings
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * REM-16: a v3 archive whose `reminders` table exists but is empty (all reminders were
 * deleted before the backup) replaces the live table — restoring it clears the live rows,
 * unlike a pre-v3 archive with no table at all, which keeps them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BackupRemindersEmptyTableTest {

    @Test
    fun `REM-16 v3 archive with an empty reminders table clears live reminders`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = context.cacheDir
        val target = File(dir, "reminders-empty-target.db")
        val archive = File(dir, "reminders-empty-archive.db")
        listOf(target, archive).forEach { file ->
            File(file.path + "-journal").delete()
            File(file.path + "-wal").delete()
            File(file.path + "-shm").delete()
            file.delete()
        }

        createDatabase(target, withRemindersTable = true, liveRow = true)
        createDatabase(archive, withRemindersTable = true, liveRow = false)

        BackupDatabaseFiles.merge(target, archive, setOf(BackupPart.SETTINGS), AppStrings(context))

        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM reminders", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("the empty archived table replaces the live rows", 0, cursor.getInt(0))
            }
            // The archive's settings rows did replace the live settings rows.
            db.rawQuery("SELECT value FROM settings WHERE key = 'theme'", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("archived", cursor.getString(0))
            }
            db.rawQuery("SELECT COUNT(*) FROM reminders WHERE id = 1", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertFalse(cursor.getInt(0) == 1)
            }
        }
    }

    private fun createDatabase(file: File, withRemindersTable: Boolean, liveRow: Boolean) {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT)")
            db.execSQL("CREATE TABLE automation_rules (id INTEGER PRIMARY KEY, last_triggered_at INTEGER)")
            db.execSQL("CREATE TABLE places (id INTEGER PRIMARY KEY)")
            db.execSQL("CREATE TABLE tariff_periods (id INTEGER PRIMARY KEY)")
            if (withRemindersTable) {
                db.execSQL("CREATE TABLE reminders (id INTEGER PRIMARY KEY, text TEXT)")
                if (liveRow) {
                    db.execSQL("INSERT INTO reminders (id, text) VALUES (1, 'Live invented reminder')")
                }
            }
            db.execSQL(
                "INSERT INTO settings (key, value) VALUES ('theme', '${if (liveRow) "live" else "archived"}')",
            )
            db.execSQL("INSERT INTO automation_rules (id, last_triggered_at) VALUES (1, 12345)")
        }
    }
}
