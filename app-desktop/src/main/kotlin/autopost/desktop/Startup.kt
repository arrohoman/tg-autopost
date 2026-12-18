package autopost.desktop

import autopost.core.data.AuditLog
import autopost.core.data.DatabaseError
import autopost.core.data.DatabaseFiles
import autopost.core.data.EncryptedDatabase
import autopost.core.data.OpenDatabase
import autopost.core.data.PinLock
import autopost.core.domain.Outcome
import autopost.core.logging.LogChannel
import autopost.core.logging.Logger
import autopost.core.logging.Logs
import autopost.core.secrets.DataProtector
import autopost.core.secrets.DpapiProtector
import autopost.core.secrets.FileSecretStore
import autopost.core.secrets.Redactor
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretName
import autopost.core.secrets.SecretStore
import autopost.core.secrets.getOrCreate
import autopost.core.secrets.randomKeySecret
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.nio.file.Path
import java.time.Clock
import kotlin.io.path.exists

/** Everything the app needs once it has started. */
class AppServices(
    val logs: Logs,
    val log: Logger,
    val secrets: SecretStore,
    private val db: OpenDatabase,
    val clock: Clock,
    /** For slow work such as PIN hashing, off the UI thread. */
    val io: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {
    val audit: AuditLog = AuditLog(db.database, clock)
    val pinLock: PinLock = PinLock(db.database, clock, audit)

    override fun close() {
        log.info("Shutting down")
        db.close()
    }
}

sealed interface StartupResult {
    data class Ready(val services: AppServices) : StartupResult

    /** [messageKey] names a plain explanation in strings.properties. */
    data class Failed(val messageKey: String) : StartupResult
}

/** The app's folders under its data folder. */
class AppPaths(base: Path) {
    val logs: Path = base.resolve("logs")
    val secrets: Path = base.resolve("secrets")
    val database: DatabaseFiles = DatabaseFiles(base.resolve("data").resolve("autopost.db"), base.resolve("backups"))
}

/**
 * Starts logging, loads the database key from the DPAPI store and opens the encrypted database,
 * migrating it (after a backup) when needed. Never creates a new key for an existing database:
 * that would hide the old data rather than recover it.
 */
fun startUp(paths: AppPaths, clock: Clock, protector: DataProtector?, redactor: Redactor = Redactor()): StartupResult {
    val logs = Logs(paths.logs, redactor, clock)
    val log = logs.logger(LogChannel.APP, "startup")
    log.info("Starting")
    if (protector == null) {
        log.error("Windows data protection (DPAPI) is not available on this system")
        return StartupResult.Failed("startup.error.noDpapi")
    }
    val secrets = FileSecretStore(paths.secrets, protector)
    val key = when (val result = loadDatabaseKey(secrets, paths.database.database.exists())) {
        is Outcome.Ok -> result.value
        is Outcome.Err -> {
            log.error("Database key unavailable: ${result.error}")
            return StartupResult.Failed(result.error)
        }
    }
    return when (val opened = EncryptedDatabase.open(paths.database, key, clock)) {
        is Outcome.Ok -> {
            opened.value.migration?.let {
                log.info("Database migrated from v${it.from} to v${it.to}; backup at ${it.backup}")
            }
            log.info("Database open at schema v${EncryptedDatabase.schemaVersion}")
            StartupResult.Ready(AppServices(logs, logs.logger(LogChannel.APP, "app"), secrets, opened.value, clock))
        }
        is Outcome.Err -> {
            log.error("Database could not be opened: ${opened.error}")
            StartupResult.Failed(messageKeyFor(opened.error))
        }
    }
}

fun platformProtector(): DataProtector? = if (DpapiProtector.isSupported()) DpapiProtector() else null

private fun loadDatabaseKey(secrets: SecretStore, databaseExists: Boolean): Outcome<Secret, String> = if (databaseExists) {
    when (val r = secrets.get(SecretName.DATABASE_KEY)) {
        is Outcome.Ok -> r.value?.let { Outcome.Ok(it) } ?: Outcome.Err("startup.error.keyMissing")
        is Outcome.Err -> Outcome.Err("startup.error.keyUnreadable")
    }
} else {
    when (val r = secrets.getOrCreate(SecretName.DATABASE_KEY) { randomKeySecret() }) {
        is Outcome.Ok -> Outcome.Ok(r.value)
        is Outcome.Err -> Outcome.Err("startup.error.keyUnreadable")
    }
}

private fun messageKeyFor(error: DatabaseError): String = when (error) {
    DatabaseError.WrongKeyOrNotADatabase -> "startup.error.wrongKey"
    is DatabaseError.NewerThanApp -> "startup.error.newerDatabase"
    is DatabaseError.BackupFailed -> "startup.error.backupFailed"
    is DatabaseError.MigrationFailed -> "startup.error.migrationFailed"
    is DatabaseError.Failed -> "startup.error.databaseFailed"
}
