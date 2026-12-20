package autopost.core.data

import autopost.core.domain.BackupKind
import autopost.core.domain.Outcome
import autopost.core.secrets.FileSecretStore
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretName
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Backups: the round trip, a wrong password, a changed file, rotation, and restoring a deleted database (Sprint 14). */
class BackupServiceTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private val password = "winter-coins-2026".toCharArray()

    private fun store(name: String = "secrets") = FileSecretStore(dir.resolve(name), TestProtector(), testRegistry)

    /** A database with one audit row, its key in [secrets], an api_hash and a Telegram session key beside it. */
    private fun setUp(secrets: FileSecretStore): DatabaseFiles {
        val f = files(dir)
        val key = newKey()
        secrets.put(SecretName.DATABASE_KEY, key)
        secrets.put(SecretName.TELEGRAM_API_HASH, Secret.of("0123456789abcdef0123456789abcdef", testRegistry))
        secrets.put(SecretName.tdlibDatabaseKey(1), Secret.of("session-key", testRegistry))
        openOk(f, key, clock).use { AuditLog(it.database, clock).append("owner", "before.backup", "app") }
        return f
    }

    private fun service(f: DatabaseFiles, secrets: FileSecretStore) = BackupService(
        f,
        secrets,
        clock,
        AuditLog(openOk(f, (secrets.get(SecretName.DATABASE_KEY) as Outcome.Ok).value!!, clock).database, clock),
        iterations = 1_000,
    )

    @Test
    fun `a backup holds the database, its key and the secrets but no Telegram session, and only the password opens it`() {
        val secrets = store()
        val f = setUp(secrets)
        val folder = dir.resolve("backups-daily")
        val made = (service(f, secrets).make(folder, password, BackupKind.DAILY, "owner") as Outcome.Ok).value
        val bytes = Files.readAllBytes(folder.resolve(made.name))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("0123456789abcdef"), "nothing readable in the file")
        val contents = (BackupArchive.open(bytes, password) as Outcome.Ok).value
        assertTrue(SecretName.TELEGRAM_API_HASH.value in contents.secrets)
        assertTrue(SecretName.DATABASE_KEY.value in contents.secrets)
        assertTrue(contents.secrets.keys.none { it.startsWith("tdlib.") }, "sessions are never in a backup")
        assertEquals(Outcome.Err(BackupReadError.WrongPasswordOrDamaged), BackupArchive.open(bytes, "wrong-password-1".toCharArray()))
        val changed = bytes.copyOf().also { it[it.size - 5] = (it[it.size - 5] + 1).toByte() }
        assertEquals(Outcome.Err(BackupReadError.WrongPasswordOrDamaged), BackupArchive.open(changed, password))
        val headerChanged = bytes.copyOf().also { it[6] = (it[6] + 1).toByte() }
        assertIs<Outcome.Err<*>>(BackupArchive.open(headerChanged, password))
        assertEquals(Outcome.Err(BackupReadError.NotABackup), BackupArchive.open("hello".toByteArray(), password))
    }

    @Test
    fun `the test restore opens the newest backup and checks its database`() {
        val secrets = store()
        val f = setUp(secrets)
        val folder = dir.resolve("backups-daily")
        val s = service(f, secrets)
        assertEquals(Outcome.Err(BackupError.NoBackup), s.testRestore(folder, password, dir.resolve("scratch")))
        s.make(folder, password, BackupKind.DAILY, "owner")
        assertIs<Outcome.Ok<*>>(s.testRestore(folder, password, dir.resolve("scratch")))
        assertIs<Outcome.Err<*>>(s.testRestore(folder, "wrong-password-1".toCharArray(), dir.resolve("scratch")))
        assertFalse(Files.exists(dir.resolve("scratch")), "the checked copy is deleted")
    }

    @Test
    fun `a deleted database is restored from a backup at the next start, sessions untouched`() {
        val secrets = store()
        val f = setUp(secrets)
        val folder = dir.resolve("backups-daily")
        val made = (service(f, secrets).make(folder, password, BackupKind.MANUAL, "owner") as Outcome.Ok).value
        // The database is lost, and so are the app's secrets on a new PC; the session key of this PC stays. The app
        // starts with a fresh, empty database, and the owner restores from there.
        Files.delete(f.database)
        secrets.delete(SecretName.TELEGRAM_API_HASH)
        val fresh = service(f, secrets)
        assertIs<Outcome.Ok<*>>(fresh.stageRestore(folder.resolve(made.name), password, "owner"))
        assertTrue(BackupService.applyPending(f, secrets, clock.instant()))
        assertFalse(BackupService.applyPending(f, secrets, clock.instant()), "applied once")
        val key = (secrets.get(SecretName.DATABASE_KEY) as Outcome.Ok).value!!
        openOk(f, key, clock).use { db ->
            assertTrue(AuditLog(db.database, clock).recent(10).any { it.action == "before.backup" }, "the data came back")
        }
        assertEquals("0123456789abcdef0123456789abcdef", (secrets.get(SecretName.TELEGRAM_API_HASH) as Outcome.Ok).value?.reveal())
        assertEquals("session-key", (secrets.get(SecretName.tdlibDatabaseKey(1)) as Outcome.Ok).value?.reveal())
        assertTrue(secrets.names().none { it.value.startsWith(BackupService.RESTORE_PREFIX) })
    }

    @Test
    fun `restoring over a database keeps the one it replaces`() {
        val secrets = store()
        val f = setUp(secrets)
        val folder = dir.resolve("backups-daily")
        val s = service(f, secrets)
        val made = (s.make(folder, password, BackupKind.MANUAL, "owner") as Outcome.Ok).value
        s.stageRestore(folder.resolve(made.name), password, "owner")
        BackupService.applyPending(f, secrets, clock.instant())
        assertTrue(Files.list(f.backupDir).use { l -> l.anyMatch { it.fileName.toString().startsWith("replaced-") } })
        assertTrue(
            secrets.names().any {
                it.value.startsWith("replaced.") && it.value.endsWith(".database.key")
            },
            "its key is kept beside it",
        )
    }

    @Test
    fun `rotation keeps 7 days and deletes the rest`() {
        val secrets = store()
        val f = setUp(secrets)
        val folder = dir.resolve("backups-daily")
        val s = service(f, secrets)
        repeat(10) {
            s.make(folder, password, BackupKind.DAILY, "owner")
            clock.advance(Duration.ofDays(1))
        }
        assertEquals(10, s.list(folder).size)
        val kept = autopost.core.domain.BackupRotation.keep(s.list(folder))
        assertEquals(10 - kept.size, s.rotate(folder))
        assertEquals(kept, s.list(folder).map { it.name }.toSet())
        assertTrue(s.list(folder).size >= 7, "at least the last 7 days")
        assertNull(s.list(folder).firstOrNull { it.at.isBefore(clock.instant().minus(Duration.ofDays(8))) })
    }

    @Test
    fun `a restore stopped midway finishes at the next start, and moves the old SQLite journal away`() {
        val secrets = store()
        val f = setUp(secrets)
        val folder = dir.resolve("backups-daily")
        val s = service(f, secrets)
        val made = (s.make(folder, password, BackupKind.MANUAL, "owner") as Outcome.Ok).value
        val journal = f.database.resolveSibling(f.database.fileName.toString() + "-journal")
        Files.writeString(journal, "left by a crash")
        assertIs<Outcome.Ok<*>>(s.stageRestore(folder.resolve(made.name), password, "owner"))
        // As if the app stopped after putting the file in place but before copying the secrets.
        Files.move(f.database.resolveSibling("restore-pending.db"), f.database, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        secrets.delete(SecretName.TELEGRAM_API_HASH)
        assertTrue(BackupService.applyPending(f, secrets, clock.instant()), "the rest is finished")
        assertEquals("0123456789abcdef0123456789abcdef", (secrets.get(SecretName.TELEGRAM_API_HASH) as Outcome.Ok).value?.reveal())
        assertTrue(secrets.names().none { it.value.startsWith(BackupService.RESTORE_PREFIX) })
        assertFalse(BackupService.applyPending(f, secrets, clock.instant()))
        // A full apply moves a journal left beside the old database away with it.
        val again = service(f, secrets)
        val second = (again.make(folder, password, BackupKind.MANUAL, "owner") as Outcome.Ok).value
        Files.writeString(journal, "left by a crash")
        again.stageRestore(folder.resolve(second.name), password, "owner")
        BackupService.applyPending(f, secrets, clock.instant())
        assertFalse(Files.exists(journal), "no old journal can roll the restored database back")
    }

    @Test
    fun `a new staging clears secrets left by an earlier one, and nothing applies without a whole staging`() {
        val secrets = store()
        val f = setUp(secrets)
        val folder = dir.resolve("backups-daily")
        val s = service(f, secrets)
        val made = (s.make(folder, password, BackupKind.MANUAL, "owner") as Outcome.Ok).value
        secrets.put(SecretName("restore.ai.gemini.key"), Secret.of("stale", testRegistry))
        assertFalse(BackupService.applyPending(f, secrets, clock.instant()), "no ready marker: nothing happens")
        s.stageRestore(folder.resolve(made.name), password, "owner")
        assertTrue(secrets.names().none { it.value == "restore.ai.gemini.key" }, "the stale one is gone")
        BackupService.applyPending(f, secrets, clock.instant())
        assertNull((secrets.get(SecretName.cloudAiKey("gemini")) as Outcome.Ok).value)
    }
}
