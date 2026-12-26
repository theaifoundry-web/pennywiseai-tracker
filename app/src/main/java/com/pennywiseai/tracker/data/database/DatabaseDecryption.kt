package com.pennywiseai.tracker.data.database

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.AndroidSQLiteDriver
import com.pennywiseai.tracker.data.diagnostics.Diagnostics
import com.pennywiseai.tracker.data.diagnostics.SpeedReport
import java.io.File
import net.zetetic.database.sqlcipher.SQLiteDatabase as CipherDatabase

/**
 * Moves a database that an earlier build of this fork encrypted with SQLCipher back to the
 * phone's own SQLite, the engine upstream PennyWise uses and measures its speed on.
 *
 * Encryption cost every connection a key derivation and every page a decrypt, and its connection
 * handling made the tabs queue behind each other. The app's storage is already private to it and
 * encrypted by Android, and cloud backup is off (`allowBackup="false"`), so the plain file does not
 * leave the phone.
 *
 * The conversion is copy, verify, then swap: `sqlcipher_export` writes a plain copy beside the
 * encrypted file, the copy must pass `quick_check` and hold the same schema version and the same
 * row count in every table, and only then is the encrypted file renamed aside as a backup and the
 * copy moved into its place. Any failure leaves the encrypted file where it was and the app keeps
 * opening it encrypted, so a failed conversion costs speed, never data. The backup is deleted
 * [BACKUP_KEEP_MILLIS] after a successful conversion.
 */
internal object DatabaseDecryption {
    private const val TAG = "DatabaseDecryption"
    private const val DONE_MARKER_FILE = "database_decrypted_at"
    private const val BACKUP_KEEP_MILLIS = 14L * 24 * 60 * 60 * 1000

    fun driver(context: Context, databaseName: String): SQLiteDriver {
        val started = SystemClock.elapsedRealtime()
        try {
            return chooseDriver(context, databaseName)
        } finally {
            val took = SystemClock.elapsedRealtime() - started
            SpeedReport.databasePrepareMillis = took
            Diagnostics.record(context, "database mode=\"${SpeedReport.databaseMode}\" prepare_ms=$took")
        }
    }

    private fun chooseDriver(context: Context, databaseName: String): SQLiteDriver {
        val dbFile = context.getDatabasePath(databaseName)
        if (!dbFile.exists() || DatabaseEncryption.isPlaintext(dbFile)) {
            dropOldBackup(context, dbFile)
            SpeedReport.databaseMode = "plain SQLite"
            return AndroidSQLiteDriver()
        }
        val converted = try {
            decrypt(context, dbFile)
        } catch (e: Exception) {
            Log.w(TAG, "Kept the encrypted database: ${e.javaClass.simpleName}: ${e.message}")
            // Class and place only: a database error's message can quote stored text.
            Diagnostics.record(context, "database conversion_error ${e.javaClass.simpleName} at ${Diagnostics.where(e)}")
            false
        }
        if (converted) {
            SpeedReport.databaseMode = "plain SQLite (converted from encrypted on this launch)"
            return AndroidSQLiteDriver()
        }
        SpeedReport.databaseMode = "encrypted (conversion failed, see log)"
        return DatabaseEncryption.driver(context, databaseName)
    }

    fun backupFile(dbFile: File) = File(dbFile.parentFile, "${dbFile.name}.encrypted-backup")

    private fun decrypt(context: Context, dbFile: File): Boolean {
        val started = System.nanoTime()
        DatabaseEncryption.loadLibrary()
        val key = DatabaseEncryption.workingKey(context, dbFile) ?: run {
            Log.w(TAG, "No key opens the encrypted database; keeping it as it is")
            Diagnostics.record(context, "database found_encrypted key=none")
            return false
        }
        // Fast: the previous build's move to the raw key worked. Slow: it never did.
        Diagnostics.record(
            context,
            "database found_encrypted key=${if (key.startsWith("x'")) "fast" else "slow"} size_kb=${dbFile.length() / 1024}"
        )
        val copy = File(dbFile.parentFile, "${dbFile.name}.decrypting")
        deleteWithSidecars(copy)

        val version: Int
        val counts: Map<String, Long>
        val encrypted = CipherDatabase.openDatabase(dbFile.path, key, null, CipherDatabase.OPEN_READWRITE, null, null)
        try {
            // Everything in the write-ahead log goes into the main file first, so the copy is whole.
            encrypted.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", emptyArray<String>()).use { it.moveToFirst() }
            version = encrypted.version
            counts = tableNames { sql -> encrypted.rawQuery(sql, emptyArray<String>()) }
                .associateWith { table -> count { sql -> encrypted.rawQuery(sql, emptyArray<String>()) }(table) }
            encrypted.rawExecSQL("ATTACH DATABASE ? AS plaintext KEY ''", copy.path)
            encrypted.rawQuery("SELECT sqlcipher_export('plaintext')", emptyArray<String>()).use { it.moveToFirst() }
            encrypted.execSQL("PRAGMA plaintext.user_version = $version")
            encrypted.execSQL("DETACH DATABASE plaintext")
        } finally {
            encrypted.close()
        }

        if (!verified(copy, version, counts)) {
            Log.w(TAG, "The plain copy did not match the encrypted database; keeping the encrypted one")
            Diagnostics.record(context, "database conversion_mismatch tables=${counts.size}")
            deleteWithSidecars(copy)
            return false
        }

        val backup = backupFile(dbFile)
        deleteWithSidecars(backup)
        if (!dbFile.renameTo(backup)) {
            Diagnostics.record(context, "database conversion_swap_failed step=backup")
            deleteWithSidecars(copy)
            return false
        }
        // The encrypted file's log pages would be applied to the plain file: they go with it.
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val side = File(dbFile.path + suffix)
            if (side.exists() && !side.renameTo(File(backup.path + suffix))) side.delete()
        }
        if (!copy.renameTo(dbFile)) {
            Diagnostics.record(context, "database conversion_swap_failed step=copy")
            // Put the encrypted file back: the app opens it as before.
            backup.renameTo(dbFile)
            deleteWithSidecars(copy)
            return false
        }
        File(context.noBackupFilesDir, DONE_MARKER_FILE).writeText(System.currentTimeMillis().toString())
        Log.i(TAG, "Database moved to plain SQLite: ${counts.size} tables, ${counts.values.sum()} rows, ${(System.nanoTime() - started) / 1_000_000} ms")
        Diagnostics.record(context, "database converted tables=${counts.size} rows=${counts.values.sum()} ms=${(System.nanoTime() - started) / 1_000_000}")
        return true
    }

    /** The copy opens in Android's own SQLite, is intact, and holds what the original held. */
    private fun verified(copy: File, version: Int, counts: Map<String, Long>): Boolean {
        if (!copy.exists() || !DatabaseEncryption.isPlaintext(copy)) return false
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(copy.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
        return try {
            val check = db.rawQuery("PRAGMA quick_check", null).use { if (it.moveToFirst()) it.getString(0) else null }
            val tables = tableNames { sql -> db.rawQuery(sql, null) }
            check == "ok" &&
                db.version == version &&
                tables.toSet() == counts.keys &&
                tables.all { table -> count { sql -> db.rawQuery(sql, null) }(table) == counts[table] }
        } finally {
            db.close()
        }
    }

    private fun tableNames(query: (String) -> android.database.Cursor): List<String> =
        query("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }

    private fun count(query: (String) -> android.database.Cursor): (String) -> Long = { table ->
        query("SELECT count(*) FROM \"${table.replace("\"", "\"\"")}\"").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
    }

    /** After the keep period the encrypted backup, its key and the key's markers go. */
    private fun dropOldBackup(context: Context, dbFile: File) {
        val marker = File(context.noBackupFilesDir, DONE_MARKER_FILE)
        if (!marker.exists()) return
        val at = marker.readText().trim().toLongOrNull() ?: return
        if (System.currentTimeMillis() - at < BACKUP_KEEP_MILLIS) return
        deleteWithSidecars(backupFile(dbFile))
        DatabaseEncryption.forgetKey(context)
        marker.delete()
        Log.i(TAG, "Encrypted backup removed")
    }

    private fun deleteWithSidecars(file: File) {
        file.delete()
        for (suffix in listOf("-wal", "-shm", "-journal")) File(file.path + suffix).delete()
    }
}
