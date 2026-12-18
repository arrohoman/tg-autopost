package autopost.core.secrets

import autopost.core.domain.Outcome
import autopost.testing.TestProtector
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileSecretStoreTest {
    @TempDir
    lateinit var dir: Path

    private val registry = SecretRegistry()

    private fun store(protector: DataProtector = TestProtector()) = FileSecretStore(dir, protector, registry)

    @Test
    fun `stores, reads back and deletes`() {
        val s = store()
        assertNull((s.get(SecretName.APPROVAL_BOT_TOKEN) as Outcome.Ok).value)
        s.put(SecretName.APPROVAL_BOT_TOKEN, Secret.of("bot-token-value-123", registry))
        assertEquals("bot-token-value-123", (s.get(SecretName.APPROVAL_BOT_TOKEN) as Outcome.Ok).value?.reveal())
        s.delete(SecretName.APPROVAL_BOT_TOKEN)
        assertNull((s.get(SecretName.APPROVAL_BOT_TOKEN) as Outcome.Ok).value)
    }

    @Test
    fun `files never hold the plain value and no temp files are left`() {
        store().put(SecretName.TELEGRAM_API_HASH, Secret.of("0123456789abcdef0123456789abcdef", registry))
        val files = dir.listDirectoryEntries()
        assertEquals(listOf("telegram.api_hash.sealed"), files.map { it.fileName.toString() })
        assertFalse(String(files.single().readBytes(), Charsets.ISO_8859_1).contains("0123456789abcdef"))
    }

    @Test
    fun `getOrCreate makes the key once`() {
        val s = store()
        val first = (s.getOrCreate(SecretName.DATABASE_KEY) { randomKeySecret(registry = registry) } as Outcome.Ok).value
        val second = (s.getOrCreate(SecretName.DATABASE_KEY) { error("must not create twice") } as Outcome.Ok).value
        assertTrue(first.sameValueAs(second))
        assertEquals(64, first.reveal().length)
    }

    @Test
    fun `a blob sealed elsewhere is reported unreadable, not thrown`() {
        Files.write(dir.resolve("backup.password.sealed"), byteArrayOf(1, 2, 3))
        val result = store().get(SecretName.BACKUP_PASSWORD)
        val error = assertIs<SecretStoreError.Unreadable>((result as Outcome.Err).error)
        assertEquals(SecretName.BACKUP_PASSWORD, error.name)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `dpapi round trip and the file is not readable as text`() {
        val s = store(DpapiProtector())
        s.put(SecretName.META_PAGE_TOKEN, Secret.of("EAAplain-page-token-value", registry))
        assertEquals("EAAplain-page-token-value", (s.get(SecretName.META_PAGE_TOKEN) as Outcome.Ok).value?.reveal())
        val raw = dir.resolve("meta.page_token.sealed").readBytes()
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("plain-page-token"))
        // A test protector cannot open a DPAPI blob.
        assertIs<Outcome.Err<*>>(store(TestProtector()).get(SecretName.META_PAGE_TOKEN))
    }
}
