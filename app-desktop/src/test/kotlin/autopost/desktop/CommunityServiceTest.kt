package autopost.desktop

import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.ApprovalMode
import autopost.core.domain.BuildProfile
import autopost.core.domain.DestinationPauseReason
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionStatus
import autopost.core.domain.Person
import autopost.core.domain.Role
import autopost.core.domain.RuleSet
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CommunityServiceTest {
    @TempDir
    lateinit var dir: Path

    private val engine = ScriptedEngine()
    private val clock = FakeClock()
    private lateinit var services: AppServices
    private lateinit var telegram: TelegramService

    private fun setUp(): CommunityService {
        services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
        telegram = TelegramService(BuildProfile.DEV, AppPaths(dir).telegram, services, "0.0.1", { Outcome.Ok(engine) })
        telegram.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
        return CommunityService(services, telegram)
    }

    @AfterTest
    fun tearDown() {
        if (::telegram.isInitialized) telegram.close()
        if (::services.isInitialized) services.close()
    }

    private suspend fun signedInAccount(): Long {
        val id = (telegram.addAccount() as Outcome.Ok).value.id
        telegram.signIn(id)
        withTimeout(10_000) { telegram.cards.first { list -> list.any { it.account.status == AccountAuthStatus.READY.name } } }
        withTimeout(10_000) { while (telegram.readySession(id) == null) kotlinx.coroutines.delay(20) }
        return id
    }

    @Test
    fun `refresh reads the account's groups, and each starts paused, waiting for permission`(): Unit = runBlocking {
        val communities = setUp()
        val account = signedInAccount()
        engine.groups = mapOf(-1001L to ("Gamers" to "gamers"), -1002L to ("Deals" to null))

        val report = (communities.refresh(account) as Outcome.Ok).value
        assertEquals(2, report.added)
        val list = communities.destinations.value
        assertEquals(setOf("Gamers", "Deals"), list.map { it.title }.toSet())
        assertTrue(list.all { it.pause?.reason == DestinationPauseReason.AWAITING_PERMISSION && it.dryRun })
        // Reading the list a second time adds nothing.
        assertEquals(0, (communities.refresh(account) as Outcome.Ok).value.added)
        // The PC's zone was taken once, as a setting, for new destinations.
        assertEquals(ZoneId.systemDefault().id, services.settings.get("defaults.time_zone"))
        assertEquals(ZoneId.systemDefault(), list.first().timeZone)
    }

    @Test
    fun `a Settings change to new-destination defaults applies to the next destination found and is in the audit log`(): Unit =
        runBlocking {
            val communities = setUp()
            val account = signedInAccount()
            engine.groups = mapOf(-1001L to ("Gamers" to "gamers"))
            communities.refresh(account)
            val first = communities.destinations.value.single().id
            val settings = services.appSettings.read()
            services.appSettings.save(settings.copy(newDestinationRules = settings.newDestinationRules.copy(maxPostsPerWeek = 2)), "owner")
            assertTrue(services.audit.recent(5).any { it.actor == "owner" && it.subject == "defaults.rule.max_posts_per_week" })

            engine.groups = mapOf(-1001L to ("Gamers" to "gamers"), -1002L to ("Deals" to null))
            communities.refresh(account)
            val second = communities.destinations.value.single { it.id != first }.id
            assertEquals(2, communities.rules(second)?.effective?.maxPostsPerWeek, "the next destination starts with the new default")
            assertEquals(4, communities.rules(first)?.effective?.maxPostsPerWeek, "a destination already found keeps its own")
        }

    @Test
    fun `only the owner can save rules that turn on auto-approve, and changes are logged under the person`(): Unit = runBlocking {
        var person = Person("member:1", "Mo", Role.MODERATOR)
        services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
        telegram = TelegramService(BuildProfile.DEV, AppPaths(dir).telegram, services, "0.0.1", { Outcome.Ok(engine) })
        telegram.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
        val communities = CommunityService(services, telegram, { person })
        val account = signedInAccount()
        engine.groups = mapOf(-1001L to ("Gamers" to "gamers"))
        communities.refresh(account)
        val id = communities.destinations.value.single().id
        val auto = RuleSet(approvalMode = ApprovalMode.AUTO_FROM_TEMPLATES)
        assertEquals(RulesSave.AutoApproveOwnerOnly, communities.saveRules(id, auto))
        assertEquals(null, communities.savePreset("auto", auto))
        assertEquals(ApprovalMode.EVERY_POST, communities.rules(id)?.effective?.approvalMode)
        assertIs<RulesSave.Saved>(communities.saveRules(id, RuleSet(maxPostsPerWeek = 3)))
        assertTrue(services.audit.recent(5).any { it.action == "rules.saved" && it.actor == "member:1" })
        person = Person.owner()
        assertIs<RulesSave.Saved>(communities.saveRules(id, auto))
        assertEquals(ApprovalMode.AUTO_FROM_TEMPLATES, communities.rules(id)?.effective?.approvalMode)
        // Where the owner turned it on, a moderator can still change the pace; the form carries the owner's choice.
        person = Person("member:1", "Mo", Role.MODERATOR)
        assertIs<RulesSave.Saved>(communities.saveRules(id, auto.copy(maxPostsPerWeek = 2)))
        assertEquals(2, communities.rules(id)?.effective?.maxPostsPerWeek)
        assertEquals(RulesSave.NotFound, communities.saveRules(9_999, RuleSet()))
    }

    @Test
    fun `an account that is not signed in reads nothing`(): Unit = runBlocking {
        val communities = setUp()
        val id = (telegram.addAccount() as Outcome.Ok).value.id
        assertEquals(Outcome.Err(RefreshProblem.NotSignedIn), communities.refresh(id))
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun `a destination's time zone must be a real zone name`(): Unit = runBlocking {
        val communities = setUp()
        val account = signedInAccount()
        engine.groups = mapOf(-1001L to ("Gamers" to "gamers"))
        communities.refresh(account)
        val id = communities.destinations.value.single().id
        assertFalse(communities.setTimeZone(id, "Dhaka"))
        assertTrue(communities.setTimeZone(id, "Asia/Dhaka"))
        assertEquals(ZoneId.of("Asia/Dhaka"), communities.destinations.value.single().timeZone)
    }

    @Test
    fun `the review watch pauses a destination whose review date passed`(): Unit = runBlocking {
        val communities = setUp()
        val account = signedInAccount()
        engine.groups = mapOf(-1001L to ("Gamers" to "gamers"))
        communities.refresh(account)
        val id = communities.destinations.value.single().id
        val record = PermissionRecord(
            PermissionStatus.ALLOWED,
            "@admin",
            clock.instant().minusSeconds(60),
            "message",
            "gift cards",
            clock.instant().plus(Duration.ofDays(1)),
            RuleSet(maxPostsPerWeek = 2),
        )
        assertIs<Outcome.Ok<*>>(communities.recordPermission(id, record))
        communities.resume(id)
        assertEquals(null, communities.destinations.value.single().pause)

        clock.advance(Duration.ofDays(2))
        communities.watchReviewDates()
        withTimeout(10_000) { communities.destinations.first { list -> list.single().pause?.reason == DestinationPauseReason.REVIEW_DUE } }
    }

    @Test
    fun `only the owner switches a destination live, only with a valid permission, and only in a build allowed to send`(): Unit =
        runBlocking {
            var person = Person("member:1", "Mo", Role.MODERATOR)
            var buildMayGoLive = false
            services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
            telegram = TelegramService(BuildProfile.DEV, AppPaths(dir).telegram, services, "0.0.1", { Outcome.Ok(engine) })
            telegram.apiKeys.save("12345", "0123456789abcdef0123456789abcdef")
            val communities = CommunityService(services, telegram, { person }, { buildMayGoLive })
            val account = signedInAccount()
            engine.groups = mapOf(-1001L to ("Gamers" to "gamers"))
            communities.refresh(account)
            val id = communities.destinations.value.single().id
            assertFalse(communities.maySwitchLive())
            assertEquals(LiveSwitch.OwnerOnly, communities.setLive(id, live = true))
            person = Person.owner()
            assertEquals(LiveSwitch.BuildIsDryRun, communities.setLive(id, live = true))
            buildMayGoLive = true
            assertEquals(LiveSwitch.NeedsPermission, communities.setLive(id, live = true), "no permission record yet")
            val record = PermissionRecord(
                PermissionStatus.ALLOWED,
                "@admin",
                clock.instant().minusSeconds(60),
                "message",
                "gift cards",
                clock.instant().plus(Duration.ofDays(30)),
                RuleSet(maxPostsPerWeek = 2),
            )
            assertIs<Outcome.Ok<*>>(communities.recordPermission(id, record))
            assertEquals(LiveSwitch.Done, communities.setLive(id, live = true))
            assertFalse(communities.destinations.value.single().dryRun)
            assertTrue(services.audit.recent(5).any { it.action == "destination.live" && it.actor == "owner" })
            buildMayGoLive = false
            assertEquals(LiveSwitch.Done, communities.setLive(id, live = false), "back to dry run is always allowed")
            assertTrue(communities.destinations.value.single().dryRun)
        }
}
