package autopost.desktop

import autopost.core.data.ResumeResult
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.AccountLimits
import autopost.core.domain.BuildProfile
import autopost.core.domain.HealthEventType
import autopost.core.domain.Outcome
import autopost.core.domain.PauseReason
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val SETTLE_MS = 30_000L

/** For the one test whose sign-out never ends: how long it waits before calling it failed. */
private const val NEVER_ENDS_WAIT_MS = 400L

class AccountManagementTest {
    @TempDir
    lateinit var dir: Path

    private val engine = ScriptedEngine()
    private val clock = FakeClock()
    private lateinit var services: AppServices
    private val opened = mutableListOf<TelegramService>()

    /**
     * [logoutWaitMs] is a ceiling, not a pause: a sign-out returns as soon as TDLib reports it. It is long because ten
     * clients on a busy CI runner can take a while (a 400 ms ceiling failed on Windows CI; the owner set 30 seconds).
     * Only a test that waits for a sign-out that never ends passes a short one.
     */
    private fun service(root: Path = AppPaths(dir).telegram, logoutWaitMs: Long = SETTLE_MS): TelegramService {
        if (!::services.isInitialized) services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
        return TelegramService(BuildProfile.DEV, root, services, "0.0.1", { Outcome.Ok(engine) }, logoutWaitMs)
            .also {
                it.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
                opened += it
            }
    }

    @AfterTest
    fun tearDown() {
        opened.forEach { it.close() }
        if (::services.isInitialized) services.close()
    }

    private fun TelegramService.add() = (addAccount() as Outcome.Ok).value

    private suspend fun TelegramService.signInAll(count: Int): List<Long> {
        val ids = (1..count).map { add().id }
        ids.forEach { assertIs<Outcome.Ok<*>>(signIn(it)) }
        withTimeout(20_000) { cards.first { list -> list.size == count && list.all { it.account.status == AccountAuthStatus.READY.name } } }
        return ids
    }

    private fun secretFiles(): Set<String> = AppPaths(dir).secrets.listDirectoryEntries().map { it.fileName.toString() }.toSet()

    @Test
    fun `ten accounts run side by side, each with its own client, folder and key`(): Unit = runBlocking {
        val t = service()
        val ids = t.signInAll(AccountLimits.MAX_ACCOUNTS)

        val params = engine.requests.map { it.second }.filter { it.contains("\"setTdlibParameters\"") }
        assertEquals(10, params.size)
        for (field in listOf("database_directory", "database_encryption_key", "files_directory")) {
            val values = params.map { Regex("\"$field\":\"([^\"]+)\"").find(it)!!.groupValues[1] }
            assertEquals(10, values.toSet().size, "every account has its own $field")
        }
        assertEquals((1..10).toSet(), engine.requests.map { it.first }.toSet(), "ten clients")
        ids.forEach { id -> assertTrue(Path.of(services.accounts.byId(id)!!.sessionFolder).resolve("db").exists()) }
        assertEquals(10, secretFiles().count { it.startsWith("tdlib.") })

        // The eleventh is refused, and nothing is created for it.
        assertIs<Outcome.Err<*>>(t.addAccount())
        assertEquals(10, t.cards.value.size)
        assertEquals(10, AppPaths(dir).telegram.listDirectoryEntries().size)
    }

    @Test
    fun `removing an account leaves none of its files and touches no other account`(): Unit = runBlocking {
        val t = service()
        val ids = t.signInAll(10)
        val victim = ids[2]
        val victimFolder = Path.of(services.accounts.byId(victim)!!.sessionFolder)
        // Files TDLib leaves behind while it runs.
        victimFolder.resolve("db").resolve("td.binlog").writeText("x")
        victimFolder.resolve("files").resolve("photos").createDirectories().resolve("a.jpg").writeText("x")
        val othersBefore = (ids - victim).associateWith { Path.of(services.accounts.byId(it)!!.sessionFolder) }
        val secretsBefore = secretFiles()

        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(victim))

        assertFalse(victimFolder.exists(), "session folder is gone")
        assertEquals(secretsBefore - "tdlib.$victim.db_key.sealed", secretFiles(), "only the victim's key is gone")
        othersBefore.forEach { (_, folder) -> assertTrue(folder.resolve("db").exists(), "other accounts are untouched") }
        assertEquals(9, t.cards.value.size)
        assertEquals("REMOVED", services.accounts.byId(victim)?.status)
        assertEquals(1, engine.sentTypes(victim.toInt()).count { it == "logOut" })
        assertEquals(0, (ids - victim).sumOf { engine.sentTypes(it.toInt()).count { type -> type == "logOut" } })
        assertTrue(services.audit.recent(200).any { it.action == "account.removed" && it.subject == "account:$victim" })

        // A late status update from the closing client does not bring it back.
        kotlinx.coroutines.delay(300)
        assertEquals("REMOVED", services.accounts.byId(victim)?.status)
        // Its place is free again.
        assertIs<Outcome.Ok<*>>(t.addAccount())
    }

    @Test
    fun `if the account cannot be signed out nothing is deleted, unless the person says so`(): Unit = runBlocking {
        val t = service(logoutWaitMs = NEVER_ENDS_WAIT_MS)
        val id = t.signInAll(1).single()
        val folder = Path.of(services.accounts.byId(id)!!.sessionFolder)
        engine.logOutEnds = false

        assertEquals(RemoveResult.Failed(RemoveProblem.LOGOUT_FAILED), t.removeAccount(id))
        assertTrue(folder.exists())
        assertTrue("tdlib.$id.db_key.sealed" in secretFiles())
        assertEquals(1, t.cards.value.size)

        assertEquals(RemoveResult.Removed(loggedOut = false), t.removeAccount(id, allowWithoutLogout = true))
        assertFalse(folder.exists())
        assertFalse("tdlib.$id.db_key.sealed" in secretFiles())
    }

    @Test
    fun `an account that never signed in is removed without a logout`(): Unit = runBlocking {
        val t = service()
        val account = t.add()
        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(account.id))
        assertTrue(engine.requests.isEmpty(), "no TDLib client was needed")
        assertEquals(0, t.cards.value.size)
    }

    @Test
    fun `a folder outside the app's own telegram folder is never deleted`(): Unit = runBlocking {
        val first = service()
        val account = first.add()
        val folder = Path.of(account.sessionFolder).createDirectories()
        folder.resolve("keep.txt").writeText("x")
        val other = service(root = dir.resolve("somewhere-else").also { Files.createDirectories(it) })

        assertEquals(RemoveResult.Failed(RemoveProblem.UNSAFE_FOLDER), other.removeAccount(account.id))
        assertTrue(folder.resolve("keep.txt").exists())
        assertEquals("NEW", services.accounts.byId(account.id)?.status)
    }

    @Test
    fun `remove all sessions signs out and clears every account`(): Unit = runBlocking {
        val t = service()
        val ids = t.signInAll(3)
        val results = t.removeAllAccounts(allowWithoutLogout = false)
        assertEquals(ids.toSet(), results.keys)
        assertTrue(results.values.all { it == RemoveResult.Removed(loggedOut = true) })
        assertEquals(0, t.cards.value.size)
        assertTrue(AppPaths(dir).telegram.listDirectoryEntries().isEmpty())
        assertTrue(secretFiles().none { it.startsWith("tdlib.") })
    }

    @Test
    fun `pause, warning and resume work through the service`(): Unit = runBlocking {
        val t = service()
        val id = t.add().id
        t.pauseAccount(id)
        assertEquals(PauseReason.OWNER, t.cards.value.single().pause?.reason)
        assertEquals(ResumeResult.Resumed, t.resumeAccount(id))
        assertEquals(null, t.cards.value.single().pause)

        t.recordWarning(id, HealthEventType.SPAM_LIMIT, "PEER_FLOOD")
        val card = t.cards.value.single()
        assertEquals(60, card.health)
        assertEquals(PauseReason.WARNING, card.pause?.reason)
        assertEquals(HealthEventType.SPAM_LIMIT, card.lastWarning?.type)
        // One more limit takes it below 50: it cannot be resumed until it recovers.
        t.recordWarning(id, HealthEventType.SPAM_LIMIT, "PEER_FLOOD")
        assertEquals(ResumeResult.RefusedLowHealth(20), t.resumeAccount(id))
        assertEquals(PauseReason.WARNING, t.cards.value.single().pause?.reason)
    }
}

class RemoveAllSessionsCommandTest {
    @TempDir
    lateinit var dir: Path

    private val engine = ScriptedEngine()
    private val clock = FakeClock()
    private val reports = mutableListOf<String>()

    private fun run(): Int =
        removeAllSessions(AppEnvironment(AppPaths(dir), BuildProfile.DEV, clock, TestProtector()), { Outcome.Ok(engine) }, reports::add)

    @Test
    fun `on a PC where the app was never set up it does nothing and creates nothing`() {
        assertEquals(RemoveSessionsExit.DONE, run())
        assertTrue(dir.listDirectoryEntries().isEmpty())
        assertTrue(reports.single().startsWith("Nothing to remove"))
    }

    @Test
    fun `it signs every account out and deletes its files`(): Unit = runBlocking {
        val services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
        val t = TelegramService(BuildProfile.DEV, AppPaths(dir).telegram, services, "0.0.1", { Outcome.Ok(engine) })
        t.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
        val ids = (1..3).map { (t.addAccount() as Outcome.Ok).value.id }
        ids.forEach { t.signIn(it) }
        withTimeout(20_000) { t.cards.first { list -> list.size == 3 && list.all { it.account.status == AccountAuthStatus.READY.name } } }
        t.close()
        services.close()

        assertEquals(RemoveSessionsExit.DONE, run())
        assertTrue(AppPaths(dir).telegram.listDirectoryEntries().isEmpty())
        assertTrue(AppPaths(dir).secrets.listDirectoryEntries().none { it.fileName.toString().startsWith("tdlib.") })
        assertEquals(3, reports.size)
    }

    @Test
    fun `an account that cannot be signed out is kept and the exit code says so`(): Unit = runBlocking {
        val services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
        val t = TelegramService(BuildProfile.DEV, AppPaths(dir).telegram, services, "0.0.1", { Outcome.Ok(engine) })
        t.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
        val id = (t.addAccount() as Outcome.Ok).value.id
        t.signIn(id)
        withTimeout(20_000) { t.cards.first { list -> list.all { it.account.status == AccountAuthStatus.READY.name } } }
        val folder = Path.of(services.accounts.byId(id)!!.sessionFolder)
        t.close()
        services.close()

        engine.logOutEnds = false
        // The command waits the normal 15 seconds for a sign-out that never comes.
        assertEquals(RemoveSessionsExit.SOME_KEPT, run(), "reports: $reports")
        assertTrue(folder.exists(), "nothing is deleted for an account that is still signed in")
        assertFalse(reports.none { it.contains("LOGOUT_FAILED") })
    }
}
