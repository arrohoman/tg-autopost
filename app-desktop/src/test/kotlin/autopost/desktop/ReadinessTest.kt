package autopost.desktop

import autopost.core.domain.BuildProfile
import autopost.core.domain.ChecklistItem
import autopost.core.domain.FirstRunChecklist
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import autopost.core.domain.Role
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The first-run checklist, backups as the owner sets them, and the support bundle (PLAN.md Sprint 14). */
class ReadinessTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private lateinit var services: AppServices
    private lateinit var telegram: TelegramService
    private lateinit var paths: AppPaths

    private fun setUp() {
        paths = AppPaths(dir.resolve("app"))
        services = (startUp(paths, clock, TestProtector()) as StartupResult.Ready).services
        telegram = TelegramService(BuildProfile.DEV, paths.telegram, services, "0.0.1", { Outcome.Ok(ScriptedEngine()) })
    }

    @AfterTest
    fun tearDown() {
        if (::telegram.isInitialized) telegram.close()
        if (::services.isInitialized) services.close()
    }

    private fun missing(backups: BackupSettings) =
        FirstRunChecklist.status(Readiness.facts(services, telegram, backups, helperPresent = false)).filterValues { !it }.keys

    @Test
    fun `a new install is not ready, and backups, terms and the API keys tick their items`() {
        setUp()
        val backups = BackupSettings(services, paths)
        val owner = Person.owner()
        assertTrue(missing(backups).containsAll(listOf(ChecklistItem.API_KEYS, ChecklistItem.BACKUPS, ChecklistItem.TERMS_ACCEPTED)))
        assertFalse(Readiness.complete(services, telegram, backups, helperPresent = false))
        // Without an image template no helper or font is needed, and with no Ollama model there is no licence to check.
        assertFalse(ChecklistItem.HELPER in missing(backups))
        assertFalse(ChecklistItem.MODEL_LICENSE in missing(backups))

        assertFalse(backups.setPassword(owner, "short".toCharArray()), "a weak password is refused")
        assertFalse(backups.setPassword(Person("member:1", "Sam", Role.MODERATOR), "winter-coins-2026".toCharArray()), "owner only")
        assertTrue(backups.setPassword(owner, "winter-coins-2026".toCharArray()))
        assertTrue(backups.setFolder(owner, dir.resolve("backups")))
        assertTrue(ChecklistItem.BACKUPS in missing(backups), "no backup made yet")
        assertTrue(backups.backUpNow(owner) is Outcome.Ok)
        assertFalse(ChecklistItem.BACKUPS in missing(backups))
        assertTrue(backups.testRestore(owner) is Outcome.Ok)
        assertEquals(true, backups.lastTest()?.second)

        services.settings.set(ReadyKeys.TERMS_ACCEPTED, ReadyKeys.TERMS_VERSION, owner.id)
        telegram.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
        assertFalse(ChecklistItem.TERMS_ACCEPTED in missing(backups))
        assertFalse(ChecklistItem.API_KEYS in missing(backups))
    }

    @Test
    fun `the live gate stays shut until the checklist passes, even in a release build`() {
        setUp()
        val closed = LiveGate(BuildProfile.RELEASE, telegram) { false }
        assertFalse(closed.mayGoLive())
        val devReady = LiveGate(BuildProfile.DEV, telegram) { true }
        assertFalse(devReady.mayGoLive(), "a dev build never goes live")
        assertFalse(devReady.buildMaySend())
        val noEnv = { emptyMap<String, String>() }
        assertTrue(LiveGate(BuildProfile.RELEASE, telegram, noEnv) { true }.mayGoLive(), "a release build with the checklist done")
        assertTrue(
            LiveGate(BuildProfile.RELEASE, telegram, noEnv) {
                false
            }.buildMaySend(),
            "a person's message is not held back by the checklist",
        )
        assertFalse(LiveGate(BuildProfile.RELEASE, telegram, { mapOf("AUTOPOST_DRY_RUN" to "1") }) { true }.mayGoLive(), "dry run forced")
    }

    @Test
    fun `the support bundle holds the logs and the install's description, with no secret in it`() {
        setUp()
        telegram.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
        services.log.info("hello from the test, call +8801712345678, token 123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw")
        val out = dir.resolve("bundle.zip")
        SupportBundle.make(services, paths, out) { autopost.core.secrets.Redactor().redact(it) }
        ZipFile(out.toFile()).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertTrue("about.txt" in names)
            assertTrue(names.any { it.startsWith("logs/") })
            val all = zip.entries().toList().joinToString("\n") { e -> zip.getInputStream(e).readAllBytes().toString(Charsets.UTF_8) }
            assertFalse("0123456789abcdef0123456789abcdef" in all)
            assertFalse("+8801712345678" in all, "no phone number")
            assertFalse("AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw" in all, "no bot token")
        }
        assertTrue(Files.exists(out))
    }

    @Test
    fun `a waiting update installs only if its signed manifest and its file still check out`() {
        setUp()
        val pair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val updates = paths.base.resolve("updates").also { Files.createDirectories(it) }
        val msi = UpdateRunner.pendingFile(updates, "9.0.0")
        Files.writeString(msi, "installer")
        val manifest = "version=9.0.0\nurl=https://u.example/a.msi\nsha256=${UpdateVerifier.sha256Of(msi)}\n".toByteArray()
        val signature = java.util.Base64.getEncoder().encodeToString(
            java.security.Signature.getInstance("Ed25519").run {
                initSign(pair.private)
                update(manifest)
                sign()
            },
        )
        fun pend() =
            services.settings.set(UpdateRunner.PENDING, java.util.Base64.getEncoder().encodeToString(manifest) + "|" + signature, "app")
        val launched = mutableListOf<Path>()

        pend()
        assertFalse(
            UpdateRunner.installPending(services, paths, null, key = null) {
                launched.add(it)
            },
            "no key built in: nothing installs",
        )
        pend()
        val other = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        assertFalse(UpdateRunner.installPending(services, paths, null, other.public) { launched.add(it) }, "another key")
        pend()
        Files.writeString(msi, "changed after the check")
        assertFalse(UpdateRunner.installPending(services, paths, null, pair.public) { launched.add(it) }, "the file changed")
        assertTrue(launched.isEmpty())
        assertEquals("", services.settings.get(UpdateRunner.PENDING))

        // The installer was cleaned away: the update is dropped and the app still starts.
        Files.delete(msi)
        pend()
        assertFalse(UpdateRunner.installPending(services, paths, null, pair.public) { launched.add(it) })
        assertEquals("", services.settings.get(UpdateRunner.PENDING))

        Files.writeString(msi, "installer")
        pend()
        assertTrue(UpdateRunner.installPending(services, paths, null, pair.public) { launched.add(it) })
        assertEquals(1, launched.size)
        assertFalse(launched.single().startsWith(updates), "the checked copy runs, not the file in the updates folder")
    }
}
