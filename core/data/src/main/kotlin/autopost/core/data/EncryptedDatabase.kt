package autopost.core.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import org.sqlite.mc.SQLiteMCSqlCipherConfig
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import kotlin.io.path.exists

/** Where the database and its pre-migration backups live. */
data class DatabaseFiles(val database: Path, val backupDir: Path)

/** Why the database could not be opened. No message here ever contains the key. */
sealed interface DatabaseError {
    /** The file is not a database, or the key is wrong (the two look the same by design). */
    data object WrongKeyOrNotADatabase : DatabaseError

    /** Made by a newer build; this build refuses to touch it. */
    data class NewerThanApp(val found: Long, val supported: Long) : DatabaseError

    data class BackupFailed(val reason: String) : DatabaseError

    /** The migration was rolled back. The file is as it was, and [backup] holds a copy from before. */
    data class MigrationFailed(val from: Long, val to: Long, val backup: Path, val reason: String) : DatabaseError

    data class Failed(val reason: String) : DatabaseError
}

data class MigrationReport(val from: Long, val to: Long, val backup: Path)

/** An open, encrypted, up-to-date database. Close it on shutdown. */
class OpenDatabase internal constructor(
    val database: AutopostDatabase,
    internal val driver: SqlDriver,
    /** Set when this open migrated the file. */
    val migration: MigrationReport?,
) : AutoCloseable {
    override fun close() = driver.close()
}

/**
 * Opens the app database, encrypted with SQLCipher v4 (through SQLite3MultipleCiphers) using a raw
 * 256-bit key that lives only in the DPAPI secret store (CLAUDE.md guardrail 11).
 *
 * An older file is copied to [DatabaseFiles.backupDir] before it is migrated. The copy is the
 * encrypted file itself, so a backup is never plain text. The migration runs in one transaction.
 */
object EncryptedDatabase {
    val schemaVersion: Long get() = AutopostDatabase.Schema.version

    fun open(files: DatabaseFiles, key: Secret, clock: Clock): Outcome<OpenDatabase, DatabaseError> {
        val isNew = !files.database.exists()
        return try {
            Files.createDirectories(files.database.toAbsolutePath().parent)
            var driver = connect(files.database, key)
            val found = try {
                verifyKey(driver)
                userVersion(driver)
            } catch (e: SQLException) {
                driver.close()
                return Outcome.Err(classify(e))
            }
            when {
                isNew || found == 0L -> {
                    createSchema(driver)
                    Outcome.Ok(OpenDatabase(AutopostDatabase(driver), driver, migration = null))
                }
                found == schemaVersion -> Outcome.Ok(OpenDatabase(AutopostDatabase(driver), driver, migration = null))
                found > schemaVersion -> {
                    driver.close()
                    Outcome.Err(DatabaseError.NewerThanApp(found, schemaVersion))
                }
                else -> {
                    driver.close()
                    val backup = try {
                        backUp(files, found, clock)
                    } catch (e: IOException) {
                        return Outcome.Err(DatabaseError.BackupFailed(e.javaClass.simpleName))
                    }
                    driver = connect(files.database, key)
                    migrate(driver, found, backup)
                }
            }
        } catch (e: SQLException) {
            Outcome.Err(classify(e))
        } catch (e: IOException) {
            Outcome.Err(DatabaseError.Failed(e.javaClass.simpleName))
        }
    }

    /** A raw encrypted connection, for tests and tools. Prefer [open]. */
    fun connect(file: Path, key: Secret): SqlDriver {
        val raw = HexFormat.of().parseHex(key.reveal())
        require(raw.size == KEY_BYTES) { "The database key must be $KEY_BYTES bytes." }
        val properties = try {
            SQLiteMCSqlCipherConfig.getV4Defaults()
                .withRawUnsaltedKey(raw)
                .build()
                .apply { enforceForeignKeys(true) }
                .toProperties()
                // Several threads (UI, TDLib sessions) each get a connection; wait for the lock instead of failing.
                .apply { setProperty("busy_timeout", BUSY_TIMEOUT_MS.toString()) }
        } finally {
            raw.fill(0)
        }
        return JdbcSqliteDriver("jdbc:sqlite:${file.toAbsolutePath()}", properties)
    }

    private fun migrate(driver: SqlDriver, from: Long, backup: Path): Outcome<OpenDatabase, DatabaseError> {
        val database = AutopostDatabase(driver)
        return try {
            database.transaction {
                AutopostDatabase.Schema.migrate(driver, from, schemaVersion)
                setUserVersion(driver, schemaVersion)
            }
            Outcome.Ok(OpenDatabase(database, driver, MigrationReport(from, schemaVersion, backup)))
        } catch (e: SQLException) {
            driver.close()
            Outcome.Err(DatabaseError.MigrationFailed(from, schemaVersion, backup, sqlReason(e)))
        }
    }

    private fun createSchema(driver: SqlDriver) {
        AutopostDatabase(driver).transaction {
            AutopostDatabase.Schema.create(driver)
            setUserVersion(driver, schemaVersion)
        }
    }

    private fun backUp(files: DatabaseFiles, version: Long, clock: Clock): Path {
        Files.createDirectories(files.backupDir)
        val stamp = STAMP.format(clock.instant())
        var target = files.backupDir.resolve("autopost-v$version-$stamp.db")
        var n = 1
        while (target.exists()) target = files.backupDir.resolve("autopost-v$version-$stamp-${n++}.db")
        return Files.copy(files.database, target)
    }

    private fun verifyKey(driver: SqlDriver) {
        driver.executeQuery(null, "SELECT count(*) FROM sqlite_master", { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0))
        }, 0)
    }

    internal fun userVersion(driver: SqlDriver): Long = driver.executeQuery(null, "PRAGMA user_version", { cursor ->
        cursor.next()
        QueryResult.Value(cursor.getLong(0) ?: 0L)
    }, 0).value

    private fun setUserVersion(driver: SqlDriver, version: Long) {
        driver.execute(null, "PRAGMA user_version = $version", 0)
    }

    private fun classify(e: SQLException): DatabaseError {
        val text = e.message.orEmpty()
        return if ("SQLITE_NOTADB" in text || "not a database" in text) {
            DatabaseError.WrongKeyOrNotADatabase
        } else {
            DatabaseError.Failed(sqlReason(e))
        }
    }

    // Only the class and SQLite code: messages can quote SQL, and the SQL never needs to reach a log.
    private fun sqlReason(e: SQLException): String = "${e.javaClass.simpleName} (code ${e.errorCode})"

    private const val KEY_BYTES = 32
    private const val BUSY_TIMEOUT_MS = 5_000
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
}
