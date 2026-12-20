package autopost.core.data

import autopost.core.domain.BackupFile
import autopost.core.domain.BackupKind
import autopost.core.domain.BackupRotation
import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretName
import autopost.core.secrets.SecretStore
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant

sealed interface BackupError {
    data object NoPassword : BackupError

    /** Only the owner does this. */
    data object NotAllowed : BackupError

    data class Read(val error: BackupReadError) : BackupError

    /** The backup opened but its database did not pass the check. */
    data class BadDatabase(val reason: String) : BackupError

    /** The backup comes from a newer version of the app. */
    data class TooNew(val version: Long) : BackupError

    data object NoBackup : BackupError

    data class Io(val reason: String) : BackupError
}

/**
 * Encrypted backups (PLAN.md Sprint 14, guardrail 11): the database file (still encrypted with its own key), that key, and
 * the app's other secrets, sealed with the owner's backup password. Telegram sessions are never in a backup, so a restore
 * brings back everything but them: each account signs in again. A restore is staged and applied at the next start, before
 * the database opens, and the database it replaces is kept beside it.
 */
class BackupService(
    private val files: DatabaseFiles,
    private val secrets: SecretStore,
    private val clock: Clock,
    private val audit: AuditLog,
    private val iterations: Int = BackupArchive.ITERATIONS,
) {
    /** Makes one backup in [folder]. The database is copied under the database lock, so it is whole. */
    fun make(folder: Path, password: CharArray, kind: BackupKind, actor: String): Outcome<BackupFile, BackupError> {
        val dbKey = (secrets.get(SecretName.DATABASE_KEY) as? Outcome.Ok)?.value ?: return Outcome.Err(BackupError.Io("no database key"))
        return try {
            val database = DbLock.run { Files.readAllBytes(files.database) }
            val kept = backedUpSecrets() + (SecretName.DATABASE_KEY.value to dbKey.reveal())
            val now = clock.instant()
            val manifest = mapOf(
                "format" to "1",
                "schema" to EncryptedDatabase.schemaVersion.toString(),
                "createdAt" to now.toString(),
                "kind" to kind.name,
            )
            val sealed = BackupArchive.seal(BackupContents(manifest, database, kept), password, iterations)
            database.fill(0)
            Files.createDirectories(folder)
            val name = BackupRotation.fileName(now, kind)
            val temp = Files.createTempFile(folder, "autopost", ".part")
            Files.write(temp, sealed)
            Files.move(temp, folder.resolve(name), StandardCopyOption.REPLACE_EXISTING)
            audit.append(actor, "backup.made", "backup", "${kind.name} $name")
            Outcome.Ok(BackupFile(name, kind, now))
        } catch (e: IOException) {
            Outcome.Err(BackupError.Io(e.javaClass.simpleName))
        }
    }

    fun list(folder: Path): List<BackupFile> = if (!Files.isDirectory(folder)) {
        emptyList()
    } else {
        Files.list(folder).use { s -> s.map { it.fileName.toString() }.toList() }.mapNotNull(BackupRotation::parse).sortedBy { it.at }
    }

    /** Deletes the backups the rotation does not keep. Returns how many it deleted. */
    fun rotate(folder: Path): Int {
        val all = list(folder)
        val keep = BackupRotation.keep(all)
        val gone = all.filter { it.name !in keep }
        gone.forEach { Files.deleteIfExists(folder.resolve(it.name)) }
        return gone.size
    }

    /**
     * Opens the newest backup with the password, writes its database to [scratch] and checks it there: its key opens it,
     * SQLite finds it whole, and its schema is not newer than this app's. The copy is deleted afterwards.
     */
    fun testRestore(folder: Path, password: CharArray, scratch: Path): Outcome<BackupFile, BackupError> {
        val newest = list(folder).maxByOrNull { it.at } ?: return Outcome.Err(BackupError.NoBackup)
        val contents = when (val r = read(folder.resolve(newest.name), password)) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> return r
        }
        return when (val checked = check(contents, scratch)) {
            null -> Outcome.Ok(newest)
            else -> Outcome.Err(checked)
        }
    }

    /**
     * Checks a backup and stages it to replace the database at the next start. Its secrets are kept in the secret store
     * under "restore." names until then; Telegram sessions stay as they are. Anything staged before is cleared first, and
     * the ready marker is written last, so only a whole staging is ever applied.
     */
    fun stageRestore(file: Path, password: CharArray, actor: String): Outcome<Unit, BackupError> {
        val contents = when (val r = read(file, password)) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> return r
        }
        check(contents, files.database.resolveSibling("restore-stage-check"))?.let { return Outcome.Err(it) }
        return try {
            Files.deleteIfExists(markerFile(files))
            secrets.names().filter { it.value.startsWith(RESTORE_PREFIX) }.forEach { secrets.delete(it) }
            for ((name, value) in contents.secrets) {
                val restoreName = runCatching { SecretName(RESTORE_PREFIX + name) }.getOrNull() ?: continue
                if (secrets.put(restoreName, Secret.of(value)) is Outcome.Err) return Outcome.Err(BackupError.Io("secret not saved"))
            }
            Files.write(pendingFile(files), contents.database)
            Files.writeString(markerFile(files), clock.instant().toString())
            audit.append(actor, "backup.restore_staged", "backup", file.fileName.toString())
            Outcome.Ok(Unit)
        } catch (e: IOException) {
            Outcome.Err(BackupError.Io(e.javaClass.simpleName))
        }
    }

    private fun read(file: Path, password: CharArray): Outcome<BackupContents, BackupError> = try {
        when (val r = BackupArchive.open(Files.readAllBytes(file), password)) {
            is Outcome.Ok -> Outcome.Ok(r.value)
            is Outcome.Err -> Outcome.Err(BackupError.Read(r.error))
        }
    } catch (e: IOException) {
        Outcome.Err(BackupError.Io(e.javaClass.simpleName))
    }

    private fun check(contents: BackupContents, scratch: Path): BackupError? {
        val keyHex = contents.secrets[SecretName.DATABASE_KEY.value] ?: return BackupError.BadDatabase("no key")
        val schema = contents.manifest["schema"]?.toLongOrNull() ?: return BackupError.BadDatabase("no schema")
        if (schema > EncryptedDatabase.schemaVersion) return BackupError.TooNew(schema)
        return try {
            Files.createDirectories(scratch)
            val copy = scratch.resolve("check.db")
            Files.write(copy, contents.database)
            val driver = EncryptedDatabase.connect(copy, Secret.of(keyHex))
            try {
                val ok = driver.executeQuery(null, "PRAGMA integrity_check", { c ->
                    app.cash.sqldelight.db.QueryResult.Value(c.next().value && c.getString(0) == "ok")
                }, 0).value
                if (ok) null else BackupError.BadDatabase("integrity")
            } finally {
                driver.close()
            }
        } catch (e: java.sql.SQLException) {
            BackupError.BadDatabase(e.javaClass.simpleName)
        } catch (e: IOException) {
            BackupError.Io(e.javaClass.simpleName)
        } finally {
            runCatching { scratch.toFile().deleteRecursively() }
        }
    }

    /** Every secret except Telegram sessions' keys, the database key (kept apart) and the backup password itself. */
    private fun backedUpSecrets(): Map<String, String> = secrets.names()
        .filter { n ->
            !n.value.startsWith("tdlib.") &&
                !n.value.startsWith(RESTORE_PREFIX) &&
                n != SecretName.BACKUP_PASSWORD &&
                n != SecretName.DATABASE_KEY
        }
        .mapNotNull { n -> (secrets.get(n) as? Outcome.Ok)?.value?.let { n.value to it.reveal() } }
        .toMap()

    companion object {
        const val RESTORE_PREFIX: String = "restore."

        private fun pendingFile(files: DatabaseFiles): Path = files.database.resolveSibling("restore-pending.db")

        private fun markerFile(files: DatabaseFiles): Path = files.database.resolveSibling("restore-pending.ready")

        /** SQLite's files beside the database: they belong to it and move with it. */
        private val COMPANIONS = listOf("-journal", "-wal", "-shm")

        /**
         * At start, before the database opens: puts a staged restore in place. It can be run again after a crash midway
         * and finishes the job. The database it replaces moves to the backups folder with its SQLite files, and its key is
         * kept under a name with the same time, so nothing is lost. Throws [IOException] when it cannot finish: the app
         * must then stop rather than open an empty database. True when a restore was applied.
         */
        fun applyPending(files: DatabaseFiles, secrets: SecretStore, now: Instant): Boolean {
            val marker = markerFile(files)
            if (!Files.exists(marker)) return false
            if (Files.exists(pendingFile(files))) putFileInPlace(files, secrets, now)
            copyStagedSecrets(secrets)
            Files.delete(marker)
            return true
        }

        private fun putFileInPlace(files: DatabaseFiles, secrets: SecretStore, now: Instant) {
            ensure(
                (secrets.get(SecretName(RESTORE_PREFIX + SecretName.DATABASE_KEY.value)) as? Outcome.Ok)?.value != null,
                "no staged key",
            )
            Files.createDirectories(files.backupDir)
            val stamp = now.toEpochMilli().toString()
            if (Files.exists(files.database)) {
                val oldKey = (secrets.get(SecretName.DATABASE_KEY) as? Outcome.Ok)?.value
                ensure(
                    oldKey == null || secrets.put(SecretName("replaced.$stamp.database.key"), oldKey) is Outcome.Ok,
                    "old key not kept",
                )
                Files.move(files.database, files.backupDir.resolve("replaced-$stamp.db"), StandardCopyOption.REPLACE_EXISTING)
            }
            for (suffix in COMPANIONS) {
                val companion = files.database.resolveSibling(files.database.fileName.toString() + suffix)
                if (Files.exists(
                        companion,
                    )
                ) {
                    Files.move(companion, files.backupDir.resolve("replaced-$stamp.db$suffix"), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            Files.createDirectories(files.database.parent)
            Files.move(pendingFile(files), files.database, StandardCopyOption.REPLACE_EXISTING)
        }

        private fun copyStagedSecrets(secrets: SecretStore) {
            for (name in secrets.names().filter { it.value.startsWith(RESTORE_PREFIX) }) {
                val value = (secrets.get(name) as? Outcome.Ok)?.value
                ensure(
                    value != null && secrets.put(SecretName(name.value.removePrefix(RESTORE_PREFIX)), value) is Outcome.Ok,
                    "a secret not restored",
                )
                secrets.delete(name)
            }
        }

        /** A step of the restore that must succeed: otherwise it stops, and the next start tries again. */
        private fun ensure(ok: Boolean, what: String) {
            if (!ok) throw IOException(what)
        }
    }
}
