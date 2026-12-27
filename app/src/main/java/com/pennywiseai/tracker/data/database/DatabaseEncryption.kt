package com.pennywiseai.tracker.data.database

import android.content.Context
import android.util.Log
import com.pennywiseai.tracker.core.DeviceSecretBox
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.driver.SQLCipherDriver
import java.io.File
import java.security.SecureRandom

/**
 * Encrypts the Room database at rest with SQLCipher.
 *
 * The passphrase is 32 random bytes made on first launch. It is sealed with an AES-GCM key that
 * never leaves the Android Keystore ([DeviceSecretBox]) and kept in `noBackupFilesDir`, so neither
 * the passphrase nor the key is copied off the phone by Android backup or device transfer. The
 * app's own backup file is unaffected: it serializes rows, not the database file.
 *
 * A database made by an earlier, unencrypted build is converted in place on the first launch of
 * this build ([encryptIfPlaintext]).
 *
 * The 32 random bytes are used as the raw AES key (`x'…'`), not as a password. A password runs
 * PBKDF2 with 256,000 iterations on every connection the pool opens, which cost close to a second
 * per connection on a phone and made every screen wait on a cold start. The random key needs no
 * stretching. Databases keyed by an earlier build with the password form are rekeyed once
 * ([useRawKey]); if that fails for any reason the password form keeps working.
 */
internal object DatabaseEncryption {
    private const val TAG = "DatabaseEncryption"
    private const val KEY_ALIAS = "pennywise_database_key"
    private const val SEALED_PASSPHRASE_FILE = "database_passphrase.sealed"
    private const val PASSPHRASE_BYTES = 32
    private const val RAW_KEY_MARKER_FILE = "database_key_raw"
    private val SQLITE_PLAINTEXT_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    @Volatile private var libraryLoaded = false

    /** A Room driver that opens [databaseName] encrypted, converting a plaintext file first. */
    fun driver(context: Context, databaseName: String): SQLCipherDriver {
        loadLibrary()
        val hex = passphrase(context)
        val dbFile = context.getDatabasePath(databaseName)
        val marker = File(context.noBackupFilesDir, RAW_KEY_MARKER_FILE)
        if (!dbFile.exists() || isPlaintext(dbFile)) {
            // A new or plaintext database is keyed with the raw key from the start.
            encryptIfPlaintext(dbFile, rawKey(hex))
            marker.createNewFile()
        } else if (!marker.exists() && useRawKey(dbFile, hex)) {
            marker.createNewFile()
        }
        val key = if (marker.exists()) rawKey(hex) else hex
        // Write-ahead logging lets screens read while a scan writes, through several connections.
        return SQLCipherDriver(key.toByteArray(Charsets.UTF_8), null, null, true)
    }

    /**
     * The key that opens the encrypted [dbFile] (the raw form, else the password form), or null
     * when the sealed key is missing or neither opens it.
     */
    fun workingKey(context: Context, dbFile: File): String? {
        if (!File(context.noBackupFilesDir, SEALED_PASSPHRASE_FILE).exists()) return null
        val hex = passphrase(context)
        return listOf(rawKey(hex), hex).firstOrNull { opensWith(dbFile, it) }
    }

    /** Removes the sealed key and its markers once no encrypted database is left to open. */
    fun forgetKey(context: Context) {
        File(context.noBackupFilesDir, SEALED_PASSPHRASE_FILE).delete()
        File(context.noBackupFilesDir, RAW_KEY_MARKER_FILE).delete()
        DeviceSecretBox.delete(KEY_ALIAS)
    }

    /** SQLCipher's raw key syntax: the hex is the AES key itself, with no key derivation. */
    private fun rawKey(hex: String) = "x'$hex'"

    /**
     * Moves a database keyed with the password form to the raw key. Returns whether the database
     * now opens with the raw key. `PRAGMA rekey` rewrites every page in one transaction, so an
     * interrupted run leaves the old key in place; a run that finished but whose marker was not
     * written is caught by trying the raw key first.
     */
    private fun useRawKey(dbFile: File, hex: String): Boolean {
        if (opensWith(dbFile, rawKey(hex))) return true
        return try {
            val db = SQLiteDatabase.openDatabase(dbFile.path, hex, null, SQLiteDatabase.OPEN_READWRITE, null, null)
            try {
                db.rawQuery("PRAGMA journal_mode = DELETE", emptyArray<String>()).use { it.moveToFirst() }
                db.rawExecSQL("PRAGMA rekey = \"${rawKey(hex)}\"")
            } finally {
                db.close()
            }
            opensWith(dbFile, rawKey(hex)).also { Log.i(TAG, "Database moved to the raw key: $it") }
        } catch (e: Exception) {
            Log.w(TAG, "Kept the password-keyed database: ${e.message}")
            false
        }
    }

    private fun opensWith(dbFile: File, key: String): Boolean = try {
        val db = SQLiteDatabase.openDatabase(dbFile.path, key, null, SQLiteDatabase.OPEN_READONLY, null, null)
        try {
            db.rawQuery("SELECT count(*) FROM sqlite_master", emptyArray<String>()).use { it.moveToFirst() }
        } finally {
            db.close()
        }
    } catch (e: Exception) {
        false
    }

    fun loadLibrary() {
        if (!libraryLoaded) {
            System.loadLibrary("sqlcipher")
            libraryLoaded = true
        }
    }

    /**
     * The hex key, made and sealed on first use. If the sealed file exists but the Keystore
     * key is gone, this throws: making a new passphrase could never open the existing database.
     */
    @Synchronized
    private fun passphrase(context: Context): String {
        val file = File(context.noBackupFilesDir, SEALED_PASSPHRASE_FILE)
        if (file.exists()) return DeviceSecretBox.open(file.readText(), KEY_ALIAS)

        val bytes = ByteArray(PASSPHRASE_BYTES).also { SecureRandom().nextBytes(it) }
        val hex = bytes.joinToString("") { "%02x".format(it) }
        val tmp = File(file.parentFile, "$SEALED_PASSPHRASE_FILE.tmp")
        tmp.writeText(DeviceSecretBox.seal(hex, KEY_ALIAS))
        if (!tmp.renameTo(file)) throw IllegalStateException("Could not store the database passphrase")
        return hex
    }

    fun isPlaintext(dbFile: File): Boolean {
        if (!dbFile.exists() || dbFile.length() < SQLITE_PLAINTEXT_HEADER.size) return false
        val header = ByteArray(SQLITE_PLAINTEXT_HEADER.size)
        dbFile.inputStream().use { if (it.read(header) != header.size) return false }
        return header.contentEquals(SQLITE_PLAINTEXT_HEADER)
    }

    /**
     * Copies a plaintext database into a new encrypted file with `sqlcipher_export`, keeps its
     * schema version, then swaps the files. The plaintext file is only replaced once the encrypted
     * copy is complete, so an interrupted run leaves the original in place to try again.
     */
    private fun encryptIfPlaintext(dbFile: File, key: String) {
        if (!isPlaintext(dbFile)) return
        Log.i(TAG, "Encrypting the existing database")
        val encrypted = File(dbFile.parentFile, "${dbFile.name}.encrypting")
        encrypted.delete()

        val plain = SQLiteDatabase.openDatabase(dbFile.path, "", null, SQLiteDatabase.OPEN_READWRITE, null, null)
        try {
            // Fold any write-ahead log into the main file, so the copy is complete and no plaintext
            // WAL is left beside the encrypted file afterwards.
            plain.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", emptyArray<String>()).use { it.moveToFirst() }
            val version = plain.version
            plain.rawExecSQL("ATTACH DATABASE ? AS encrypted KEY ?", encrypted.path, key)
            plain.rawQuery("SELECT sqlcipher_export('encrypted')", emptyArray<String>()).use { it.moveToFirst() }
            plain.execSQL("PRAGMA encrypted.user_version = $version")
            plain.execSQL("DETACH DATABASE encrypted")
        } finally {
            plain.close()
        }

        // rename() replaces the plaintext file in one step: there is never a moment with neither.
        if (!encrypted.renameTo(dbFile)) throw IllegalStateException("Could not replace the database with its encrypted copy")
        for (suffix in listOf("-wal", "-shm", "-journal")) File(dbFile.path + suffix).delete()
        Log.i(TAG, "Database encrypted")
    }
}
