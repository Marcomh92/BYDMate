package com.bydmate.app.data.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.room.RoomDatabase
import com.bydmate.app.R
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.di.AppModule
import com.bydmate.app.util.AppStrings
import java.io.File

/**
 * SQL on detached copies of the database (#238): trimming an export to its parts and merging the
 * chosen parts of an archive into a copy of the live database. Never touches the live file.
 */
@Suppress("TooManyFunctions") // one SQL helper per archive part, table and settings-key operation
internal object BackupDatabaseFiles {

    // Tables every BYDMate database has had since backups exist (schema 15): a file without
    // them is some other SQLite database.
    private val CORE_TABLES = listOf("trips", "charges", "automation_rules", "settings", "places", "last_state")

    /** The reminder index table; a pre-v3 archive without the table keeps the live one (REM-16). */
    private const val REMINDERS_TABLE = "reminders"

    /** The first schema with the `reminders` table; older archives say nothing about reminders. */
    const val REMINDERS_SCHEMA_VERSION = 26

    /**
     * [snapshot] without runtime state and without the parts outside [parts]. Deleted rows must not
     * survive in free pages of the file (a token in an archive without Keys): secure_delete zeroes
     * them and VACUUM rebuilds the file from live rows only.
     */
    fun trimmedCopy(snapshot: ByteArray, parts: Set<BackupPart>, tempDir: File, strings: AppStrings): ByteArray {
        val tmp = File.createTempFile("backup_trim_", ".db", tempDir)
        try {
            tmp.writeBytes(snapshot)
            SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }
                inTransaction(db) { dropRows(db, parts) }
                db.execSQL("VACUUM")
                check(quickCheck(db)) { strings.get(R.string.backup_error_export_integrity) }
            }
            return tmp.readBytes()
        } finally {
            deleteWithSideFiles(tmp)
        }
    }

    private fun dropRows(db: SQLiteDatabase, parts: Set<BackupPart>) {
        val dropped = BackupPart.entries.filter { it !in parts }
        (BackupParts.RUNTIME_TABLES + dropped.flatMap(BackupParts::tablesOf))
            .forEach { db.execSQL("DELETE FROM `$it`") }
        // When a rule last fired is this head unit's state: another device would inherit its cooldown.
        db.execSQL("UPDATE automation_rules SET last_triggered_at = NULL")
        val runtimeKeys = BackupParts.RUNTIME_SETTINGS_KEYS.toTypedArray()
        db.delete("settings", "key IN ${List(runtimeKeys.size) { "?" }.joinToString(",", "(", ")")}", runtimeKeys)
        for (part in dropped) {
            val (where, args) = BackupParts.settingsKeyFilter(part)
            db.delete("settings", where, args)
        }
    }

    /**
     * Replaces [selected] parts of [target] with the same parts of [archive]; both share one schema.
     * The runtime tables and keys of [target] stay as they are, and so do live reminders when the
     * archive predates the `reminders` table (REM-16). An archive whose `reminders` table exists
     * with no rows still replaces the live table, so restoring a cleared-reminders backup clears
     * the car too.
     */
    fun merge(target: File, archive: File, selected: Set<BackupPart>, strings: AppStrings) {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("ATTACH DATABASE ? AS archive", arrayOf(archive.path))
            inTransaction(db) {
                selected.forEach { replacePart(db, it) }
                // An archive of v3.17.5 or older carries when each rule last fired on the source
                // device: a later clock there would hold cooldown rules back here.
                if (BackupPart.SETTINGS in selected) db.execSQL("UPDATE main.automation_rules SET last_triggered_at = NULL")
                // The open trip of the live state points into the history just replaced.
                if (BackupPart.TABLES in selected) db.execSQL("UPDATE last_state SET open_trip_id = NULL")
                // This connection does not enforce foreign keys, and quick_check does not look at
                // them: an orphan row would reach Room, which does. Throwing rolls the merge back.
                val orphans = db.rawQuery("PRAGMA main.foreign_key_check", null).use { it.count }
                check(orphans == 0) { strings.get(R.string.backup_error_fk_violation) }
            }
            db.execSQL("DETACH DATABASE archive")
            check(quickCheck(db)) { strings.get(R.string.backup_error_merge_integrity) }
        }
    }

    /** Tables and settings keys of [part] in `main` become exactly those of `archive`. */
    private fun replacePart(db: SQLiteDatabase, part: BackupPart) {
        val tables = BackupParts.tablesOf(part)
        val keepLive = keepLiveTable(db, part, REMINDERS_TABLE)
        tables.asReversed().forEach { table ->
            if (table != REMINDERS_TABLE || !keepLive) db.execSQL("DELETE FROM main.`$table`")
        }
        for (table in tables) {
            if (table == REMINDERS_TABLE && keepLive) continue
            copyRows(db, table)
        }
        val (where, args) = BackupParts.settingsKeyFilter(part)
        db.execSQL("DELETE FROM main.settings WHERE $where", args)
        db.execSQL("INSERT INTO main.settings (key, value) SELECT key, value FROM archive.settings WHERE $where", args)
    }

    /** Appends the rows of `archive.[table]` to `main.[table]`. */
    private fun copyRows(db: SQLiteDatabase, table: String) {
        // Named columns: a migrated database appends added columns, a fresh one has them in
        // entity order, so the two may list the same columns in a different order.
        val columns = db.rawQuery("PRAGMA main.table_info(`$table`)", null).use { c ->
            val name = c.getColumnIndexOrThrow("name")
            buildList { while (c.moveToNext()) add("`${c.getString(name)}`") }
        }.joinToString(",")
        db.execSQL("INSERT INTO main.`$table` ($columns) SELECT $columns FROM archive.`$table`")
    }

    /**
     * Makes the reminders of [target] those of [live]; both have the current schema. Used when a
     * whole archive older than [REMINDERS_SCHEMA_VERSION] replaces the database (REM-16).
     */
    fun copyReminders(target: File, live: File, strings: AppStrings) {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            // Attached under the alias copyRows reads from; here it is the live copy.
            db.execSQL("ATTACH DATABASE ? AS archive", arrayOf(live.path))
            inTransaction(db) {
                db.execSQL("DELETE FROM main.`$REMINDERS_TABLE`")
                copyRows(db, REMINDERS_TABLE)
            }
            db.execSQL("DETACH DATABASE archive")
            check(quickCheck(db)) { strings.get(R.string.backup_error_merge_integrity) }
        }
    }

    /**
     * Removes the empty `reminders` table that migrating a pre-v3 archive created, so [merge]
     * sees that the archive never had one.
     */
    fun dropReminders(archive: File) {
        SQLiteDatabase.openDatabase(archive.path, null, SQLiteDatabase.OPEN_READWRITE)
            .use { it.execSQL("DROP TABLE IF EXISTS `$REMINDERS_TABLE`") }
    }

    /**
     * True when [table] of [part] keeps the live rows instead of the archive's (REM-16): an
     * archive without a `reminders` table says nothing about reminders, and replacing the live
     * table would delete every reminder stored in the car. An archive that has the table — even
     * with no rows, because all reminders were deleted before backing up — replaces the live
     * table, so the restore reproduces the backed-up state.
     */
    private fun keepLiveTable(db: SQLiteDatabase, part: BackupPart, table: String): Boolean {
        if (part != BackupPart.SETTINGS || table != REMINDERS_TABLE) return false
        return !archiveHasTable(db, table)
    }

    /** True when the attached `archive` database has a table named [table]. */
    private fun archiveHasTable(db: SQLiteDatabase, table: String): Boolean =
        db.rawQuery(
            "SELECT COUNT(*) FROM archive.sqlite_master WHERE type = 'table' AND name = ?",
            arrayOf(table),
        ).use { it.moveToFirst() && it.getInt(0) > 0 }

    /**
     * Brings [archive] (a file in the app's database folder) of an older schema to the current one
     * through the app's own migrations; Room validates the result against the schema.
     */
    fun migrate(context: Context, archive: File, strings: AppStrings) {
        val version = SQLiteDatabase.openDatabase(archive.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
        check(version <= AppDatabase.SCHEMA_VERSION) { newerArchiveMessage(version, strings) }
        // Room would create an empty schema over it and the merge would wipe the chosen parts.
        check(version >= 1) { strings.get(R.string.backup_error_not_bydmate_db) }
        if (version == AppDatabase.SCHEMA_VERSION) return
        val archiveDb = AppModule.withMigrations(Room.databaseBuilder(context, AppDatabase::class.java, archive.name))
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
        try {
            archiveDb.openHelper.writableDatabase
        } finally {
            archiveDb.close()
        }
    }

    fun newerArchiveMessage(schema: Int, strings: AppStrings) =
        strings.get(R.string.backup_error_newer_archive, schema, AppDatabase.SCHEMA_VERSION)

    /**
     * Verify [file] is a readable, structurally intact BYDMate database.
     * Throws IllegalStateException (and deletes the temp file) if it is not a SQLite file,
     * fails quick_check, lacks a Room schema version or the core tables, or has rows that break
     * a foreign key. Opened read-only so a backup from an older (but compatible) schema is not
     * migrated here. Returns its `PRAGMA user_version`: the schema Room stamped on it.
     */
    fun validate(file: File, strings: AppStrings): Int {
        val db = try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        } catch (e: SQLiteException) {
            file.delete()
            throw IllegalStateException(strings.get(R.string.backup_error_db_not_sqlite), e)
        }
        val version = db.version
        val problem = try {
            val tables = CORE_TABLES.joinToString(",") { "'$it'" }
            val coreTables = db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name IN ($tables)", null)
                .use { it.moveToFirst(); it.getInt(0) }
            when {
                !quickCheck(db) -> strings.get(R.string.backup_error_db_integrity)
                // A full archive is swapped in as is: Room would fail on the next start.
                version < 1 || coreTables < CORE_TABLES.size -> strings.get(R.string.backup_error_not_bydmate_db)
                db.rawQuery("PRAGMA foreign_key_check", null).use { it.count } > 0 -> strings.get(R.string.backup_error_fk_violation)
                else -> null
            }
        } catch (_: SQLiteException) {
            strings.get(R.string.backup_error_db_integrity)
        } finally {
            db.close()
        }
        if (problem != null) {
            file.delete()
            error(problem)
        }
        return version
    }

    private fun quickCheck(db: SQLiteDatabase): Boolean =
        db.rawQuery("PRAGMA quick_check", null).use { c ->
            c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)
        }

    private inline fun inTransaction(db: SQLiteDatabase, block: () -> Unit) {
        db.beginTransaction()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** A temp database with the side files SQLite may have left next to it. */
    fun deleteWithSideFiles(file: File) {
        listOf("", "-journal", "-wal", "-shm").forEach { File(file.path + it).delete() }
    }
}
