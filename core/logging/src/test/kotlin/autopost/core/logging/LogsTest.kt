package autopost.core.logging

import autopost.core.secrets.Redactor
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretRegistry
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogsTest {
    @TempDir
    lateinit var dir: Path

    private val registry = SecretRegistry()
    private val clock = FakeClock()

    private fun logs(maxBytes: Long = RotatingLogFile.DEFAULT_MAX_BYTES, maxFiles: Int = 5) =
        Logs(dir, Redactor(registry), clock, maxBytes, maxFiles)

    private fun allLogText(): String = dir.listDirectoryEntries("*.log").joinToString("\n") { it.readText() }

    @Test
    fun `lines carry UTC time, level and component`() {
        logs().logger(LogChannel.APP, "startup").info("Database opened")
        assertEquals("2026-12-18T10:00:00Z INFO [startup] Database opened\n", dir.resolve("app.log").readText())
    }

    @Test
    fun `channels write to their own files`() {
        val l = logs()
        l.logger(LogChannel.APP, "a").info("one")
        l.logger(LogChannel.HELPER, "h").info("two")
        l.logger(LogChannel.TDLIB, "t").info("three")
        assertEquals(setOf("app.log", "helper.log", "tdlib.log"), dir.listDirectoryEntries().map { it.fileName.toString() }.toSet())
    }

    @Test
    fun `secrets never reach the log files, in messages or in exceptions`() {
        val botToken = Secret.of("7000000001:AAF-registered-bot-token-value-xyz12", registry)
        val apiHash = Secret.of("a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6", registry)
        val dbKey = Secret.of("plain-database-key-material", registry)
        val log = logs().logger(LogChannel.APP, "test")

        log.info("bot token is ${botToken.reveal()} and hash ${apiHash.reveal()}")
        log.info("Signing in +447700900654 with code sent")
        log.error("Open failed", IllegalStateException("could not open with key ${dbKey.reveal()}"))
        log.warn("TDLib said: {\"phone_number\":\"+447700900123\",\"api_hash\":\"ffffeeeeddddccccbbbbaaaa99998888\"}")
        log.info("masked value $dbKey in a template")

        val text = allLogText()
        for (leak in listOf(
            botToken.reveal(),
            apiHash.reveal(),
            dbKey.reveal(),
            "447700900654",
            "7700900654",
            "447700900123",
            "ffffeeeeddddccccbbbbaaaa99998888",
        )) {
            assertFalse(text.contains(leak), "leaked: $leak")
        }
        assertTrue(text.contains("IllegalStateException"), "the error type is still useful in the log")
        assertTrue(text.contains(Secret.MASK))
    }

    @Test
    fun `rotates at the size limit and keeps at most five files`() {
        val log = logs(maxBytes = 200).logger(LogChannel.APP, "r")
        repeat(100) { i -> log.info("line $i " + "x".repeat(40)) }
        val files = dir.listDirectoryEntries("app*.log").map { it.fileName.toString() }.sorted()
        assertEquals(listOf("app.1.log", "app.2.log", "app.3.log", "app.4.log", "app.log"), files)
        dir.listDirectoryEntries("app*.log").forEach { assertTrue(it.fileSize() <= 200, "${it.fileName} is ${it.fileSize()} bytes") }
        // Newest line is in app.log, older ones moved down.
        assertTrue(dir.resolve("app.log").readText().contains("line 99 "))
        assertFalse(allLogText().contains("line 0 "))
    }

    @Test
    fun `defaults are 10 MB times 5 files`() {
        assertEquals(10L * 1024 * 1024, RotatingLogFile.DEFAULT_MAX_BYTES)
        assertEquals(5, RotatingLogFile.DEFAULT_MAX_FILES)
        assertFalse(dir.resolve("app.log").exists())
    }
}
