package autopost.core.data

import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    /** Makes a database exactly as a v1 build left it, with some rows in it. */
    private fun makeV1(f: DatabaseFiles, key: autopost.core.secrets.Secret) {
        java.nio.file.Files.createDirectories(f.database.parent)
        val driver = EncryptedDatabase.connect(f.database, key)
        try {
            driver.runScript(resource("schema-v1.sql"))
            driver.execute(null, "PRAGMA user_version = 1", 0)
            driver.execute(
                null,
                "INSERT INTO audit_log (at_ms, actor, action, subject, detail) VALUES (1, 'owner', 'v1.row', 'app', '')",
                0,
            )
            driver.execute(null, "INSERT INTO settings (setting_key, setting_value, updated_at_ms) VALUES ('join.daily_limit', '5', 1)", 0)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `v1 to v2 runs, keeps the data and leaves an encrypted backup`() {
        val f = files(dir)
        val key = newKey()
        makeV1(f, key)

        val db = openOk(f, key, clock)
        db.use {
            val report = checkNotNull(it.migration)
            assertEquals(1L, report.from)
            assertEquals(2L, report.to)
            assertEquals(2L, EncryptedDatabase.userVersion(it.driver))
            assertEquals(listOf("v1.row"), AuditLog(it.database, clock).recent().map { e -> e.action })
            assertEquals("5", it.database.settingsQueries.get("join.daily_limit").executeAsOne())
            assertFalse(PinLock(it.database, clock, AuditLog(it.database, clock), iterations = 1_000).isPinSet())

            // The backup is the v1 file, still encrypted, named with the UTC time.
            assertTrue(report.backup.exists())
            assertEquals("autopost-v1-20261218T100000Z.db", report.backup.fileName.toString())
            assertFalse(String(report.backup.readBytes(), Charsets.ISO_8859_1).startsWith("SQLite format 3"))
            val backupDriver = EncryptedDatabase.connect(report.backup, key)
            try {
                assertEquals(1L, EncryptedDatabase.userVersion(backupDriver))
                assertFalse("app_lock" in backupDriver.queryStrings("SELECT name FROM sqlite_master WHERE type = 'table'"))
            } finally {
                backupDriver.close()
            }
        }
        // Opening again does not migrate or back up again.
        openOk(f, key, clock).use { assertEquals(null, it.migration) }
        assertEquals(1, f.backupDir.listDirectoryEntries().size)
    }

    @Test
    fun `a migrated database has exactly the schema of a new one`() {
        val key = newKey()
        val migrated = files(dir.resolve("m"))
        makeV1(migrated, key)
        val fresh = files(dir.resolve("f"))

        fun schemaOf(f: DatabaseFiles): List<String> = openOk(f, key, clock).use { db ->
            db.driver.queryStrings("SELECT type || ' ' || name || ' ' || sql FROM sqlite_master WHERE sql IS NOT NULL ORDER BY type, name")
                .map { it.replace(Regex("\\s+"), " ").trim() }
        }
        assertEquals(schemaOf(fresh), schemaOf(migrated))
    }
}
