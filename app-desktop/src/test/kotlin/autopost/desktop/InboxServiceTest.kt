package autopost.desktop

import autopost.core.data.NewInquiry
import autopost.core.domain.BuildProfile
import autopost.core.domain.InquiryKind
import autopost.core.domain.InquiryOutcome
import autopost.core.domain.Outcome
import autopost.core.domain.PauseReason
import autopost.core.domain.Person
import autopost.core.domain.Role
import autopost.testing.FakeClock
import autopost.testing.TestProtector
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The inbox: who sees and does what, and when a reply is refused (PLAN.md Sprint 13, guardrails 3 and 10). */
class InboxServiceTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private lateinit var services: AppServices
    private lateinit var telegram: TelegramService
    private var person: Person = Person.owner()
    private var buildIsLive = true

    private fun setUp(): InboxService {
        services = (startUp(AppPaths(dir), clock, TestProtector()) as StartupResult.Ready).services
        telegram = TelegramService(BuildProfile.DEV, AppPaths(dir).telegram, services, "0.0.1", { Outcome.Ok(ScriptedEngine()) })
        return InboxService(services, telegram, { person }) { buildIsLive }
    }

    @AfterTest
    fun tearDown() {
        if (::telegram.isInitialized) telegram.close()
        if (::services.isInitialized) services.close()
    }

    private fun account(): Long = (telegram.addAccount() as Outcome.Ok).value.id

    private fun message(account: Long, id: Long, user: Long = 55) = NewInquiry(
        account, user, id, user, "Rafa", "rafa", InquiryKind.DIRECT, null, "How much?", clock.instant(),
    )

    @Test
    fun `the owner sees every inquiry and assigns it, a member sees only theirs and cannot assign`(): Unit = runBlocking {
        val inbox = setUp()
        val a = account()
        services.inbox.add(message(a, 1))
        services.inbox.add(message(a, 2, user = 66))
        val first = inbox.list().first { it.messageId == 1L }.id
        assertEquals(2, inbox.list().size)
        services.pinLock.setPin("613428".toCharArray(), null)
        val sam = (services.team.add("Sam", Role.MODERATOR, "482915".toCharArray(), "owner") as autopost.core.data.TeamChange.Done).member
        val ana = (services.team.add("Ana", Role.STAFF, "591736".toCharArray(), "owner") as autopost.core.data.TeamChange.Done).member
        assertFalse(inbox.assign(first, Person.memberId(ana.id)), "staff have no inbox, so nothing is assigned to them")
        assertTrue(inbox.assign(first, Person.memberId(sam.id)))

        person = sam.asPerson()
        assertEquals(listOf(first), inbox.list().map { it.id })
        assertTrue(inbox.contacts().isEmpty() && inbox.saveContact(first) == null, "contacts are the owner's")
        assertFalse(inbox.forgetSender(first))
        assertFalse(inbox.assign(first, "member:8"), "only the owner assigns")
        assertTrue(inbox.setOutcome(first, InquiryOutcome.SOLD))
        val other = services.inbox.list(null).first { it.messageId == 2L }.id
        assertFalse(inbox.setOutcome(other, InquiryOutcome.SPAM), "not theirs")

        person = ana.asPerson()
        assertTrue(inbox.list().isEmpty(), "staff have no inbox unless the owner grants it")
    }

    @Test
    fun `a reply is refused when the account is paused, waiting or not signed in, and nothing is kept`(): Unit = runBlocking {
        val inbox = setUp()
        val a = account()
        services.inbox.add(message(a, 1))
        val id = inbox.list().single().id
        buildIsLive = false
        assertEquals(InboxProblem.DRY_RUN, inbox.reply(id, "It is $4.99"), "a dev build never sends for real")
        buildIsLive = true
        assertEquals(InboxProblem.NOT_SIGNED_IN, inbox.reply(id, "It is $4.99"))
        assertEquals(InboxProblem.EMPTY, inbox.reply(id, "   "))
        services.posts.waitAccount(a, clock.instant().plusSeconds(300), "test")
        assertEquals(InboxProblem.WAITING, inbox.reply(id, "It is $4.99"))
        services.health.pause(a, PauseReason.OWNER, "owner")
        assertEquals(InboxProblem.ACCOUNT_PAUSED, inbox.reply(id, "It is $4.99"))
        assertTrue(inbox.replies(id).isEmpty())
    }

    @Test
    fun `deleting a sender on request removes all they sent`(): Unit = runBlocking {
        val inbox = setUp()
        val a = account()
        services.inbox.add(message(a, 1))
        services.inbox.add(message(a, 2))
        val contact = inbox.saveContact(inbox.list().first().id)!!
        assertEquals(1, inbox.contacts().size)
        assertTrue(inbox.deleteContact(contact.id))
        assertTrue(inbox.list().isEmpty())
        assertTrue(inbox.contacts().isEmpty())
    }

    @Test
    fun `a refused answer obeys Telegram like a post does - the account or the group waits, or is paused`(): Unit = runBlocking {
        val inbox = setUp()
        val a = account()
        services.destinations.sync(
            a,
            listOf(autopost.core.domain.JoinedChat(-101, "Gamers", null, autopost.core.domain.CommunityKind.SUPERGROUP)),
            false,
            autopost.core.data.NewDestinationDefaults(autopost.core.domain.Defaults.NEW_DESTINATION_RULES, java.time.ZoneId.of("UTC")),
            "owner",
        )
        val group = services.destinations.list(a).single()
        services.destinations.resume(group.id, "owner")
        val q = autopost.core.data.InquiryView(1, a, -101, 9, 55, "Rafa", null, InquiryKind.REPLY, null, "?", clock.instant(), null, null)
        inbox.obey(q, autopost.telegram.PostingResult.Failed(429, "SLOWMODE_WAIT_30"))
        assertTrue(checkNotNull(services.posts.destinationWaitUntil(group.id)) > clock.instant())
        inbox.obey(q, autopost.telegram.PostingResult.Failed(420, "FLOOD_WAIT_60"))
        assertTrue(checkNotNull(services.posts.accountWaitUntil(a)) > clock.instant())
        inbox.obey(q, autopost.telegram.PostingResult.Failed(403, "CHAT_WRITE_FORBIDDEN"))
        assertTrue(services.destinations.byId(group.id)?.pause != null)
    }

    @Test
    fun `the send log export quotes every field and defuses spreadsheet formulas`() {
        setUp()
        assertEquals("time,mode,post,group,account,words", Dashboard.sendLogCsv(services, java.time.Instant.EPOCH).lines().first())
        assertEquals("\"'=HYPERLINK(\"\"x\"\")\"", Dashboard.csv("=HYPERLINK(\"x\")"))
        assertEquals("\"'\tcmd\"", Dashboard.csv("\tcmd"))
        assertEquals("\"'-2+3\"", Dashboard.csv("-2+3"))
        assertEquals("\"Coins, 500\"", Dashboard.csv("Coins, 500"))
    }
}
