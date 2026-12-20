package autopost.desktop

import autopost.core.data.AdminRequestRecord
import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.AdminRequestKind
import autopost.core.domain.BuildProfile
import autopost.core.domain.CommunityKind
import autopost.core.domain.CommunityStage
import autopost.core.domain.FoundGroup
import autopost.core.domain.JoinGate
import autopost.core.domain.JoinOutcome
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import autopost.core.domain.Role
import autopost.core.domain.SearchFilter
import autopost.core.domain.SearchSource
import autopost.telegram.AdminSend
import autopost.telegram.BotPage
import autopost.telegram.GroupFinder
import autopost.telegram.JoinResult
import autopost.telegram.SearchError
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Find groups service with a fake Telegram side: every press is one press, and the limits hold (guardrails 3 to 5). */
class GroupSearchServiceTest {
    @TempDir
    lateinit var dir: Path

    private val engine = ScriptedEngine()
    private val clock = FakeClock()
    private lateinit var services: AppServices
    private lateinit var telegram: TelegramService
    private val finder = FakeFinder()
    private var person: Person = Person.owner()
    private var releaseBuild = true

    private fun setUp(): GroupSearchService {
        services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
        telegram = TelegramService(BuildProfile.DEV, AppPaths(dir).telegram, services, "0.0.1", { Outcome.Ok(engine) })
        telegram.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
        return GroupSearchService(services, telegram, { person }, { finder }) { releaseBuild }
    }

    @AfterTest
    fun tearDown() {
        if (::telegram.isInitialized) telegram.close()
        if (::services.isInitialized) services.close()
    }

    private suspend fun signedInAccount(): Long {
        val id = (telegram.addAccount() as Outcome.Ok).value.id
        telegram.signIn(id)
        withTimeout(10_000) {
            telegram.cards.first { list ->
                list.any {
                    it.account.id == id &&
                        it.account.status == AccountAuthStatus.READY.name
                }
            }
        }
        withTimeout(10_000) { while (telegram.readySession(id) == null) delay(20) }
        return id
    }

    private fun group(chatId: Long = -1001) =
        FoundGroup(chatId, "Gift Hub", "gift_hub", CommunityKind.SUPERGROUP, 1200, "", false, setOf(SearchSource.TELEGRAM), clock.instant())

    @Test
    fun `a role without Find groups gets nothing, and Telegram is never asked`(): Unit = runBlocking {
        val service = setUp()
        val account = signedInAccount()
        person = Person("member:1", "Sam", Role.MODERATOR)
        assertEquals(Outcome.Err(FindProblem.NotAllowed), service.search(account, SearchFilter(keywords = "gift")))
        assertIs<Outcome.Err<*>>(service.join(account, group()))
        assertEquals(0, finder.calls.size)
    }

    @Test
    fun `a flood wait on a search makes the whole account wait, and no press goes from it meanwhile`(): Unit = runBlocking {
        val service = setUp()
        val account = signedInAccount()
        finder.searchResult = Outcome.Err(SearchError.FloodWait(600))
        val first = (service.search(account, SearchFilter(keywords = "gift")) as Outcome.Ok).value
        assertTrue(first.problems.any { it is FindProblem.Search && it.error is SearchError.FloodWait })
        val until = assertNotNull(services.posts.accountWaitUntil(account), "the scheduler waits too")
        assertTrue(until >= clock.instant().plusSeconds(600))
        val calls = finder.calls.size
        assertIs<FindProblem.Waiting>((service.search(account, SearchFilter(keywords = "gift")) as Outcome.Err).error)
        assertIs<FindProblem.Waiting>((service.join(account, group()) as Outcome.Err).error)
        assertEquals(calls, finder.calls.size, "nothing was asked during the wait")
        clock.advance(Duration.ofSeconds(601))
        finder.searchResult = Outcome.Ok(listOf(group()))
        assertIs<Outcome.Ok<*>>(service.search(account, SearchFilter(keywords = "gift")))
    }

    @Test
    fun `a join flood wait stops joining for the wait plus a day and makes the account wait`(): Unit = runBlocking {
        val service = setUp()
        val account = signedInAccount()
        finder.joinResult = JoinResult(JoinOutcome.FLOOD_WAIT, "FLOOD_WAIT_300", 300)
        assertEquals(Outcome.Ok(JoinOutcome.FLOOD_WAIT), service.join(account, group()))
        assertNotNull(services.posts.accountWaitUntil(account))
        clock.advance(Duration.ofMinutes(20))
        assertIs<JoinGate.Stopped>(service.joinGate(account))
    }

    @Test
    fun `two quick presses never both pass the join limits`(): Unit = runBlocking {
        val service = setUp()
        val account = signedInAccount()
        val results = listOf(-1001L, -1002L).map { id -> async { service.join(account, group(id)) } }.awaitAll()
        assertEquals(1, results.count { it is Outcome.Ok })
        assertIs<FindProblem.Limit>((results.single { it is Outcome.Err } as Outcome.Err).error)
        assertEquals(1, finder.calls.count { it.startsWith("join") })
    }

    @Test
    fun `a group another account joined or asked to join is refused`(): Unit = runBlocking {
        val service = setUp()
        val a = signedInAccount()
        val b = signedInAccount()
        finder.joinResult = JoinResult(JoinOutcome.REQUESTED, "INVITE_REQUEST_SENT", null)
        assertEquals(Outcome.Ok(JoinOutcome.REQUESTED), service.join(a, group()))
        assertEquals(Outcome.Err(FindProblem.OtherAccount(a)), service.join(b, group()))
        assertEquals(1, finder.calls.count { it.startsWith("join") })
    }

    @Test
    fun `a search bot that is off is never written to`(): Unit = runBlocking {
        val service = setUp()
        val account = signedInAccount()
        val r = (service.search(account, SearchFilter(keywords = "gift", sources = setOf(SearchSource.SEMAGRAM))) as Outcome.Ok).value
        assertTrue(FindProblem.BotOff in r.problems)
        assertTrue(finder.calls.none { it.startsWith("askBot") })
        // Switched on only with the date its terms were checked, and only by the owner.
        assertTrue(!service.botSettings.save(SearchBotSetting(SearchSource.SEMAGRAM, on = true, termsChecked = null)))
        person = Person("member:1", "Sam", Role.MODERATOR)
        assertTrue(!service.botSettings.save(SearchBotSetting(SearchSource.SEMAGRAM, true, java.time.LocalDate.of(2026, 12, 20))))
        person = Person.owner()
        assertTrue(service.botSettings.save(SearchBotSetting(SearchSource.SEMAGRAM, true, java.time.LocalDate.of(2026, 12, 20))))
        service.search(account, SearchFilter(keywords = "gift", sources = setOf(SearchSource.SEMAGRAM)))
        assertEquals(1, finder.calls.count { it.startsWith("askBot") }, "one message per press")
    }

    @Test
    fun `an admin request with no answer is recorded, a flood wait waits, and PEER_FLOOD pauses the account`(): Unit = runBlocking {
        val service = setUp()
        val account = signedInAccount()
        val ids = listOf(-1001L, -1002L, -1003L).map { chat ->
            assertEquals(Outcome.Ok(JoinOutcome.JOINED), service.join(account, group(chat)))
            clock.advance(Duration.ofMinutes(11))
            services.destinations.list(account).single { it.chatId == chat }.id
        }
        finder.adminResult = Outcome.Ok(AdminSend.Unclear)
        assertEquals(Outcome.Ok(AdminRequestRecord.Recorded(AdminRequestKind.FIRST)), service.sendAdminRequest(ids[0], "@admin", "Hello"))
        assertEquals(CommunityStage.PERMISSION_ASKED, services.destinations.byId(ids[0])!!.stage)
        assertIs<Outcome.Ok<*>>(service.sendAdminRequest(ids[0], "@admin", "Hello again"))
        assertEquals(1, finder.calls.count { it.startsWith("admin") }, "a second first request is refused before Telegram")

        finder.adminResult = Outcome.Ok(AdminSend.Failed(420, "FLOOD_WAIT_120"))
        assertIs<Outcome.Err<*>>(service.sendAdminRequest(ids[1], "@admin", "Hello"))
        assertNotNull(services.posts.accountWaitUntil(account))
        clock.advance(Duration.ofSeconds(121))

        finder.adminResult = Outcome.Ok(AdminSend.Failed(400, "PEER_FLOOD"))
        assertIs<Outcome.Err<*>>(service.sendAdminRequest(ids[2], "@admin", "Hello"))
        assertTrue(services.health.isPaused(account))
        assertEquals(Outcome.Err(FindProblem.AccountPaused), service.sendAdminRequest(ids[1], "@admin", "Hello"))
    }

    @Test
    fun `a test build never sends an admin request`(): Unit = runBlocking {
        val service = setUp()
        val account = signedInAccount()
        assertEquals(Outcome.Ok(JoinOutcome.JOINED), service.join(account, group()))
        val id = services.destinations.list(account).single().id
        releaseBuild = false
        assertEquals(Outcome.Err(FindProblem.DryRunBuild), service.sendAdminRequest(id, "@admin", "Hello"))
        assertTrue(finder.calls.none { it.startsWith("admin") })
    }

    @Test
    fun `there is no join-all, every join takes exactly one group`() {
        val joins = GroupSearchService::class.java.declaredMethods.filter { it.name.contains("join", ignoreCase = true) }
        assertTrue(joins.isNotEmpty())
        for (f in joins) {
            assertTrue(f.parameterTypes.none { Collection::class.java.isAssignableFrom(it) || it.isArray }, f.name)
        }
    }

    /** A scripted Telegram side that records every call. */
    private class FakeFinder : GroupFinder {
        val calls = mutableListOf<String>()
        var searchResult: Outcome<List<FoundGroup>, SearchError> = Outcome.Ok(emptyList())
        var joinResult = JoinResult(JoinOutcome.JOINED, "", null)
        var adminResult: Outcome<AdminSend, SearchError> = Outcome.Ok(AdminSend.Sent)

        override suspend fun search(query: String) = searchResult.also { calls += "search:$query" }

        override suspend fun lookUp(username: String, source: SearchSource): Outcome<FoundGroup?, SearchError> =
            Outcome.Ok<FoundGroup?>(null).also { calls += "lookUp:$username" }

        override suspend fun join(chatId: Long): Outcome<JoinResult, SearchError> {
            calls += "join:$chatId"
            delay(50)
            return Outcome.Ok(joinResult)
        }

        override suspend fun startBot(bot: SearchSource): Outcome<Unit, SearchError> = Outcome.Ok(Unit).also {
            calls +=
                "startBot"
        }

        override suspend fun askBot(bot: SearchSource, query: String): Outcome<BotPage, SearchError> =
            Outcome.Ok(BotPage(bot, 900, 1, listOf("gift_hub"), null)).also { calls += "askBot:$query" }

        override suspend fun moreFromBot(page: BotPage): Outcome<BotPage, SearchError> = Outcome.Ok(page).also { calls += "more" }

        override suspend fun sendAdminRequest(adminUsername: String, text: String) = adminResult.also { calls += "admin:$adminUsername" }
    }
}
