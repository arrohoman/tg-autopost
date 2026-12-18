package autopost.desktop

import autopost.core.data.ResumeResult
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.BuildProfile
import autopost.core.domain.HealthEventType
import autopost.core.domain.Outcome
import autopost.core.domain.PauseReason
import autopost.core.secrets.SecretName
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The cases the Opus review of Sprint 3 found: what must never be deleted, never come back, never reset. */
/**
 * A ceiling, not a pause: the tests that succeed return as soon as the scripted client settles. It is generous because the
 * Windows CI machine sometimes takes more than 3 seconds under load.
 */
private const val SETTLE_MS = 20_000L

/** For the tests that expect the logout to time out. */
private const val SHORT_WAIT_MS = 600L

class AccountRemovalSafetyTest {
    @TempDir
    lateinit var dir: Path

    private val engine = ScriptedEngine()
    private val clock = FakeClock()
    private lateinit var services: AppServices
    private val opened = mutableListOf<TelegramService>()
    private val root get() = AppPaths(dir).telegram

    private fun service(logoutWaitMs: Long = SETTLE_MS, telegramRoot: Path = root): TelegramService {
        if (!::services.isInitialized) services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
        return TelegramService(BuildProfile.DEV, telegramRoot, services, "0.0.1", { Outcome.Ok(engine) }, logoutWaitMs).also {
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

    private fun secretFiles() = AppPaths(dir).secrets.listDirectoryEntries().map { it.fileName.toString() }.toSet()

    private fun isWindows() = System.getProperty("os.name").orEmpty().startsWith("Windows")

    @Test
    fun `accounts signed in before a restart are signed out only once TDLib is ready`(): Unit = runBlocking {
        val first = service()
        val ids = first.signInAll(2)
        first.close()

        val second = service()
        assertEquals(RemoveResult.Removed(loggedOut = true), second.removeAccount(ids[0]))

        val logOutClient = engine.requests.single { it.second.contains("\"logOut\"") }.first
        val sent = engine.sentTypes(logOutClient)
        assertTrue(sent.indexOf("logOut") > sent.indexOf("setTdlibParameters"), "logOut came before TDLib had its parameters: $sent")
        assertEquals(1, second.cards.value.size)
    }

    @Test
    fun `only the exact folder of the account is ever deleted`(): Unit = runBlocking {
        val t = service()
        val real = t.add()
        val realFolder = Path.of(real.sessionFolder).createDirectories().also { it.resolve("keep.txt").writeText("x") }
        root.resolve("stray.txt").writeText("x")
        val outside = dir.resolve("outside").createDirectories().also { it.resolve("keep.txt").writeText("x") }

        val wrongFolders: List<(Long) -> String> = listOf(
            { root.toString() },
            { root.parent.toString() },
            { root.resolve("account-$it").resolve("..").toString() },
            { root.resolve("account-$it").resolve("db").toString() },
            { realFolder.resolve(".").toString() },
            { outside.toString() },
        )
        for (folderFor in wrongFolders) {
            val bad = (services.accounts.add("Bad", "test", folderFor) as Outcome.Ok).value
            assertEquals(RemoveResult.Failed(RemoveProblem.UNSAFE_FOLDER), t.removeAccount(bad.id), "folder ${bad.sessionFolder}")
            assertEquals("NEW", services.accounts.byId(bad.id)?.status, "an unsafe account is left as it is")
            // Make room under the 10 account limit.
            services.accounts.markRemoved(bad.id, "test")
        }
        assertTrue(realFolder.resolve("keep.txt").exists())
        assertTrue(root.resolve("stray.txt").exists())
        assertTrue(outside.resolve("keep.txt").exists())
    }

    @Test
    fun `a junction inside the account folder is removed itself, never what it points to`(): Unit = runBlocking {
        assumeTrue(isWindows(), "junctions are a Windows thing")
        val t = service()
        val account = t.add()
        val folder = Path.of(account.sessionFolder).createDirectories()
        val target = dir.resolve("precious").createDirectories().also { it.resolve("keep.txt").writeText("x") }
        val link = folder.resolve("files-link")
        val made = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start()
        assertEquals(0, made.waitFor(), "could not make a junction here")

        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(account.id))
        assertFalse(folder.exists())
        assertTrue(target.resolve("keep.txt").exists(), "what the junction pointed to must survive")
    }

    @Test
    fun `files still in use keep the account, and removing works once they are free`(): Unit = runBlocking {
        assumeTrue(isWindows(), "Windows refuses to delete a file that is open without sharing")
        val t = service()
        val account = t.add()
        val folder = Path.of(account.sessionFolder)
        val locked = folder.resolve("db").createDirectories().resolve("td.binlog")
        FileOutputStream(locked.toFile()).use {
            assertEquals(RemoveResult.Failed(RemoveProblem.FOLDER_NOT_DELETED), t.removeAccount(account.id))
            assertTrue(services.accounts.byId(account.id)?.status != "REMOVED", "the account stays so it can be tried again")
        }
        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(account.id))
        assertFalse(folder.exists())
    }

    @Test
    fun `a key file that cannot be deleted keeps the account, and a retry finishes the job`(): Unit = runBlocking {
        val t = service()
        val account = t.add()
        // A directory with something in it cannot be deleted as a file.
        val stuck = AppPaths(dir).secrets.resolve("tdlib.${account.id}.db_key.sealed").createDirectories()
        stuck.resolve("x").writeText("x")

        assertEquals(RemoveResult.Failed(RemoveProblem.KEY_NOT_DELETED), t.removeAccount(account.id))
        assertEquals("NEW", services.accounts.byId(account.id)?.status)

        stuck.resolve("x").toFile().delete()
        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(account.id))
        assertFalse(stuck.exists())
    }

    @Test
    fun `removing an account and adding the same Telegram account again does not clear its warning`(): Unit = runBlocking {
        engine.userIdFor = { 777L }
        val t = service()
        val first = t.signInAll(1).single()
        withTimeout(10_000) { t.cards.first { list -> list.any { it.account.telegramUserId == 777L } } }
        t.recordWarning(first, HealthEventType.SPAM_LIMIT, "PEER_FLOOD")
        t.recordWarning(first, HealthEventType.SPAM_LIMIT, "PEER_FLOOD")
        assertEquals(ResumeResult.RefusedLowHealth(20), t.resumeAccount(first))

        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(first))
        val again = t.add().id
        assertEquals(100, t.cards.value.single().health, "a new slot starts clean until Telegram says who it is")
        assertIs<Outcome.Ok<*>>(t.signIn(again))
        val card = withTimeout(10_000) { t.cards.first { list -> list.any { it.account.telegramUserId == 777L } } }.single()

        assertEquals(20, card.health)
        assertEquals(PauseReason.WARNING, card.pause?.reason)
        assertEquals(ResumeResult.RefusedLowHealth(20), t.resumeAccount(again))
    }

    @Test
    fun `one Telegram account never holds two slots`(): Unit = runBlocking {
        engine.userIdFor = { 42L }
        val t = service()
        t.signInAll(2)
        val cards = withTimeout(10_000) {
            t.cards.first { list ->
                list.count { it.pause?.reason == PauseReason.DUPLICATE_ACCOUNT } == 1 &&
                    list.count { it.account.telegramUserId == 42L } == 1
            }
        }
        val duplicate = cards.single { it.pause?.reason == PauseReason.DUPLICATE_ACCOUNT }
        assertEquals(null, duplicate.account.telegramUserId)
        // It cannot be resumed, and its client is closed so nothing runs for the same Telegram account twice.
        assertEquals(ResumeResult.RefusedAccountConflict(PauseReason.DUPLICATE_ACCOUNT), t.resumeAccount(duplicate.account.id))
        withTimeout(10_000) { while (engine.requests.count { it.second.contains("\"close\"") } < 1) kotlinx.coroutines.delay(20) }
    }

    @Test
    fun `a removed account never signs in again and nothing is created for it`(): Unit = runBlocking {
        val t = service()
        val id = t.signInAll(1).single()
        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(id))
        val folder = Path.of(services.accounts.byId(id)!!.sessionFolder)

        assertEquals(Outcome.Err(SignInStartProblem.AccountRemoved), t.signIn(id))
        assertFalse(folder.exists())
        assertFalse("tdlib.$id.db_key.sealed" in secretFiles())
        assertEquals(RemoveResult.Failed(RemoveProblem.NOT_FOUND), t.removeAccount(id))
    }

    @Test
    fun `a paused account can be removed`(): Unit = runBlocking {
        val t = service()
        val id = t.signInAll(1).single()
        t.pauseAccount(id)
        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(id))
        assertEquals(0, t.cards.value.size)
    }

    @Test
    fun `pressing Continue twice at once makes one client, not two`(): Unit = runBlocking {
        val t = service()
        val id = t.add().id
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = pool.invokeAll(List(8) { Callable { (t.signIn(id) as Outcome.Ok).value } }).map { it.get() }
            results.forEach { assertSame(results.first(), it) }
        } finally {
            pool.shutdown()
        }
        withTimeout(10_000) { t.cards.first { list -> list.all { it.account.status == AccountAuthStatus.READY.name } } }
        assertEquals(1, engine.requests.map { it.first }.toSet().size, "one TDLib client")
    }

    @Test
    fun `a signed-in account whose client closes before it can say is never treated as signed out`(): Unit = runBlocking {
        val first = service()
        val id = first.signInAll(1).single()
        first.close()
        engine.parametersFail = true
        val folder = Path.of(services.accounts.byId(id)!!.sessionFolder)

        val second = service(logoutWaitMs = SHORT_WAIT_MS)
        assertEquals(RemoveResult.Failed(RemoveProblem.LOGOUT_FAILED), second.removeAccount(id))
        assertTrue(folder.exists(), "nothing is deleted for an account that may still be signed in")
        assertTrue("tdlib.$id.db_key.sealed" in secretFiles())
        assertEquals(0, engine.requests.count { it.second.contains("\"logOut\"") }, "no logOut was sent")

        // The person may still choose to remove it from this PC; the card then says the session stays active.
        assertEquals(RemoveResult.Removed(loggedOut = false), second.removeAccount(id, allowWithoutLogout = true))
        assertFalse(folder.exists())
    }

    @Test
    fun `a status left at signing in by a crash does not skip the logout`(): Unit = runBlocking {
        val first = service()
        val id = first.signInAll(1).single()
        first.close()
        services.accounts.setStatus(id, "SIGNING_IN", "test")

        assertEquals(RemoveResult.Removed(loggedOut = true), service().removeAccount(id))
        val logOutClient = engine.requests.single { it.second.contains("\"logOut\"") }.first
        assertTrue(engine.sentTypes(logOutClient).let { it.indexOf("logOut") > it.indexOf("setTdlibParameters") })
    }

    @Test
    fun `an account that is waiting for a phone number has nothing to sign out`(): Unit = runBlocking {
        engine.afterParameters = "authorizationStateWaitPhoneNumber"
        val t = service()
        val id = t.add().id
        val session = (t.signIn(id) as Outcome.Ok).value
        withTimeout(10_000) { session.view.first { it.state.step == autopost.core.domain.SignInStep.WAIT_PHONE_NUMBER } }

        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(id))
        assertEquals(0, engine.requests.count { it.second.contains("\"logOut\"") })
    }

    @Test
    fun `a slot signed in as a different Telegram account is paused, closed and cannot be resumed`(): Unit = runBlocking {
        engine.userIdFor = { clientId -> if (clientId == 1) 111L else 222L }
        val first = service()
        val id = first.signInAll(1).single()
        withTimeout(10_000) { first.cards.first { list -> list.any { it.account.telegramUserId == 111L } } }
        first.close()

        val second = service()
        second.resumeSignedInAccounts()
        val card = withTimeout(10_000) {
            second.cards.first { list -> list.any { it.pause?.reason == PauseReason.DIFFERENT_USER } }
        }.single()
        assertEquals(111L, card.account.telegramUserId, "the slot stays tied to the user it belongs to")
        assertEquals(ResumeResult.RefusedAccountConflict(PauseReason.DIFFERENT_USER), second.resumeAccount(id))
    }

    @Test
    fun `a client that never confirms its close is replaced on the next sign-in, and closing again does not wait`(): Unit = runBlocking {
        engine.ignoreClose = true
        val t = service()
        val id = t.signInAll(1).single()
        val first = (t.signIn(id) as Outcome.Ok).value

        assertFalse(first.close(waitMs = 300), "TDLib never said Closed")
        assertTrue(first.disposed)
        withTimeout(2_000) { assertFalse(first.close(waitMs = 300)) }
        val next = (t.signIn(id) as Outcome.Ok).value
        assertFalse(next === first, "a dead session is never handed out again")
    }

    @Test
    fun `no sign-in can start while the account is being removed`(): Unit = runBlocking {
        val t = service(logoutWaitMs = SHORT_WAIT_MS)
        val id = t.signInAll(1).single()
        engine.logOutEnds = false

        val removal = async(kotlinx.coroutines.Dispatchers.Default) { t.removeAccount(id) }
        kotlinx.coroutines.delay(200)
        assertEquals(Outcome.Err(SignInStartProblem.AccountRemoved), t.signIn(id))
        assertEquals(RemoveResult.Failed(RemoveProblem.LOGOUT_FAILED), removal.await())

        // Once it failed, the account is an ordinary account again.
        assertIs<Outcome.Ok<*>>(t.signIn(id))
    }

    @Test
    fun `a second removal of the same account says it is already being removed`(): Unit = runBlocking {
        val t = service(logoutWaitMs = SHORT_WAIT_MS)
        val id = t.signInAll(1).single()
        engine.logOutEnds = false

        val first = async(kotlinx.coroutines.Dispatchers.Default) { t.removeAccount(id) }
        kotlinx.coroutines.delay(200)
        assertEquals(RemoveResult.Failed(RemoveProblem.ALREADY_REMOVING), t.removeAccount(id))
        assertEquals(RemoveResult.Failed(RemoveProblem.LOGOUT_FAILED), first.await())
    }

    @Test
    fun `a data folder that sits behind a junction is removed like any other`(): Unit = runBlocking {
        assumeTrue(isWindows(), "junctions are a Windows thing")
        val real = dir.resolve("real-telegram").createDirectories()
        val link = dir.resolve("linked-telegram")
        val made = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), real.toString()).redirectErrorStream(true).start()
        assertEquals(0, made.waitFor(), "could not make a junction here")

        val t = service(telegramRoot = link)
        val account = t.add()
        val folder = Path.of(account.sessionFolder).createDirectories()
        folder.resolve("db").createDirectories().resolve("td.binlog").writeText("x")

        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(account.id))
        assertFalse(real.resolve("account-${account.id}").exists())
        assertTrue(real.exists(), "only the account folder is removed, never what the path went through")
    }

    @Test
    fun `a close that Telegram did not report as a logout is never taken for one`(): Unit = runBlocking {
        val t = service(logoutWaitMs = SHORT_WAIT_MS)
        val id = t.signInAll(1).single()
        val folder = Path.of(services.accounts.byId(id)!!.sessionFolder)
        engine.logOutSkipsLoggingOut = true

        assertEquals(RemoveResult.Failed(RemoveProblem.LOGOUT_FAILED), t.removeAccount(id))
        assertTrue(folder.exists(), "the session may still be active on Telegram, so nothing is deleted")
    }

    @Test
    fun `a logout that never finished is not taken for one on a second try, even after a restart`(): Unit = runBlocking {
        engine.logOutStopsAtLoggingOut = true
        val first = service(logoutWaitMs = SHORT_WAIT_MS)
        val id = first.signInAll(1).single()
        val folder = Path.of(services.accounts.byId(id)!!.sessionFolder)
        // What TDLib keeps on disk while the session still exists.
        folder.resolve("db").createDirectories().resolve("td.binlog").writeText("x")

        assertEquals(RemoveResult.Failed(RemoveProblem.LOGOUT_FAILED), first.removeAccount(id))
        withTimeout(10_000) { first.cards.first { list -> list.single().account.status == AccountAuthStatus.SIGNED_OUT.name } }
        first.close()

        // The saved status now says "signed out", but Telegram never confirmed it and its data is still on disk.
        val second = service(logoutWaitMs = SHORT_WAIT_MS)
        assertEquals(RemoveResult.Failed(RemoveProblem.LOGOUT_FAILED), second.removeAccount(id))
        assertTrue(folder.exists(), "nothing is deleted while the session may still be active")
        assertTrue("tdlib.$id.db_key.sealed" in secretFiles())
    }

    @Test
    fun `a signed-out account with nothing of TDLib left on disk is removed without starting a client`(): Unit = runBlocking {
        val t = service()
        val id = t.signInAll(1).single()
        t.signOut(id)
        withTimeout(10_000) { t.cards.first { list -> list.single().account.status == AccountAuthStatus.SIGNED_OUT.name } }
        withTimeout(10_000) { while (engine.requests.none { it.second.contains("\"logOut\"") }) kotlinx.coroutines.delay(20) }
        val clientsBefore = engine.requests.map { it.first }.toSet()

        assertEquals(RemoveResult.Removed(loggedOut = true), t.removeAccount(id))
        assertEquals(clientsBefore, engine.requests.map { it.first }.toSet(), "no new client was needed")
    }

    @Test
    fun `a slot that conflicts with another is not reconnected at the next start`(): Unit = runBlocking {
        engine.userIdFor = { clientId -> if (clientId == 1) 111L else 222L }
        val first = service()
        val id = first.signInAll(1).single()
        withTimeout(10_000) { first.cards.first { list -> list.any { it.account.telegramUserId == 111L } } }
        first.close()

        val second = service()
        second.resumeSignedInAccounts()
        withTimeout(10_000) { second.cards.first { list -> list.any { it.pause?.reason == PauseReason.DIFFERENT_USER } } }
        second.close()
        val clients = engine.requests.map { it.first }.toSet()

        val third = service()
        third.resumeSignedInAccounts()
        kotlinx.coroutines.delay(300)
        assertEquals(clients, engine.requests.map { it.first }.toSet(), "no client was started for the conflicting slot of account $id")
    }
}

class RemoveSessionsCommandTest {
    @TempDir
    lateinit var dir: Path

    private val engine = ScriptedEngine()
    private val reports = mutableListOf<String>()

    private fun env() = AppEnvironment(AppPaths(dir), BuildProfile.DEV, FakeClock(), TestProtector())

    @Test
    fun `on a PC where the app was never set up the command creates nothing at all`() {
        assertEquals(RemoveSessionsExit.DONE, removeSessionsCommand(env(), { Outcome.Ok(engine) }, reports::add))
        assertTrue(dir.listDirectoryEntries().isEmpty(), "no data folder, no lock file, nothing: ${dir.listDirectoryEntries()}")
    }

    @Test
    fun `it refuses while the app is open`() {
        (startUp(AppPaths(dir), FakeClock(), TestProtector()) as StartupResult.Ready).services.close()
        val open = SingleInstance.acquire(dir) {}
        try {
            assertEquals(RemoveSessionsExit.APP_RUNNING, removeSessionsCommand(env(), { Outcome.Ok(engine) }, reports::add))
        } finally {
            (open as InstanceRole.Primary).close()
        }
        assertTrue(reports.single().contains("is open"))
    }

    @Test
    fun `with the app closed it removes what is there`() {
        (startUp(AppPaths(dir), FakeClock(), TestProtector()) as StartupResult.Ready).services.close()
        assertEquals(RemoveSessionsExit.DONE, removeSessionsCommand(env(), { Outcome.Ok(engine) }, reports::add))
        assertTrue(Files.exists(AppPaths(dir).database.database), "the database stays; only sessions are removed")
        assertEquals(SecretName.DATABASE_KEY.value + ".sealed", AppPaths(dir).secrets.listDirectoryEntries().single().fileName.toString())
    }
}
