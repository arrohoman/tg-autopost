package autopost.desktop

import autopost.core.data.EncryptedDatabase
import autopost.core.domain.Outcome
import autopost.core.secrets.FileSecretStore
import autopost.core.secrets.SecretName
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartupTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private val protector = TestProtector()

    private fun start(): StartupResult = startUp(AppPaths(dir), clock, protector)

    @Test
    fun `first start creates the key and the encrypted database, and later starts reuse them`() {
        val paths = AppPaths(dir)
        assertIs<StartupResult.Ready>(start()).services.close()
        assertTrue(paths.database.database.exists())
        assertEquals(listOf("database.key.sealed"), paths.secrets.listDirectoryEntries().map { it.fileName.toString() })

        val again = assertIs<StartupResult.Ready>(start()).services
        again.close()
    }

    @Test
    fun `a missing key never gets replaced by a new one`() {
        val paths = AppPaths(dir)
        assertIs<StartupResult.Ready>(start()).services.close()
        paths.secrets.resolve("database.key.sealed").deleteExisting()

        assertEquals(StartupResult.Failed("startup.error.keyMissing"), start())
        assertFalse(paths.secrets.resolve("database.key.sealed").exists(), "a new key must not be created")
    }

    @Test
    fun `no DPAPI means no start`() {
        assertEquals(StartupResult.Failed("startup.error.noDpapi"), startUp(AppPaths(dir), clock, protector = null))
    }

    @Test
    fun `the database key never appears in the logs`() {
        val services = assertIs<StartupResult.Ready>(start()).services
        services.log.info("debug dump of the key: ${services.secrets.get(SecretName.DATABASE_KEY)}")
        val key = (FileSecretStore(AppPaths(dir).secrets, protector).get(SecretName.DATABASE_KEY) as Outcome.Ok).value!!
        services.log.info("accidental raw key ${key.reveal()}")
        services.close()
        val logText = AppPaths(dir).logs.listDirectoryEntries().joinToString("\n") { it.readText() }
        assertTrue(logText.contains("Database open at schema v${EncryptedDatabase.schemaVersion}"))
        assertFalse(logText.contains(key.reveal()))
    }
}
