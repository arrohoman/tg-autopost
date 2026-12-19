package autopost.core.data

import autopost.core.domain.AdminRequestGate
import autopost.core.domain.AdminRequestKind
import autopost.core.domain.CommunityKind
import autopost.core.domain.CommunityStage
import autopost.core.domain.Defaults
import autopost.core.domain.DestinationPauseReason
import autopost.core.domain.FoundGroup
import autopost.core.domain.JoinGate
import autopost.core.domain.JoinOutcome
import autopost.core.domain.Outcome
import autopost.core.domain.PlanningDecision
import autopost.core.domain.PlanningGate
import autopost.core.domain.SearchSource
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroupSearchRepositoryTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private val defaults = NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, ZoneId.of("UTC"))

    private class Kit(
        val db: OpenDatabase,
        val repo: GroupSearchRepository,
        val destinations: DestinationRepository,
        val accounts: AccountRepository,
    )

    private fun withKit(block: (Kit) -> Unit) = openOk(files(dir), newKey(), clock).use { db ->
        val audit = AuditLog(db.database, clock)
        val destinations = DestinationRepository(db.database, clock, audit)
        block(
            Kit(
                db,
                GroupSearchRepository(db.database, clock, audit, destinations),
                destinations,
                AccountRepository(db.database, clock, audit),
            ),
        )
    }

    private fun Kit.account(label: String = "A"): Long = (accounts.add(label, "owner") { "telegram/account-$it" } as Outcome.Ok).value.id

    private fun found(chatId: Long = -1001, source: SearchSource = SearchSource.TELEGRAM, members: Int = 1200) = FoundGroup(
        chatId, "Gift cards $chatId", "gifts${-chatId}", CommunityKind.SUPERGROUP, members, "about", false,
        setOf(
            source,
        ),
        clock.instant(),
    )

    @Test
    fun `found groups merge their sources and are dropped after 7 days`(): Unit = withKit { k ->
        k.repo.keep(listOf(found()))
        k.repo.keep(listOf(found(source = SearchSource.SEMAGRAM, members = 1500)))
        val kept = k.repo.found(-1001)!!
        assertEquals(setOf(SearchSource.TELEGRAM, SearchSource.SEMAGRAM), kept.sources)
        assertEquals(1500, kept.members)
        assertEquals(kept, k.repo.freshByUsername("GIFTS1001"))
        clock.advance(Duration.ofDays(7))
        assertNull(k.repo.freshByUsername("gifts1001"))
        k.repo.keep(emptyList())
        assertTrue(k.repo.recent().isEmpty())
    }

    @Test
    fun `a joined group becomes the joining account's destination, paused and never a target without a record`(): Unit = withKit { k ->
        val a = k.account()
        val group = found()
        k.repo.recordJoin(a, group, JoinAttempt(JoinOutcome.JOINED, "", null), "owner", defaults)
        val d = k.destinations.list(a).single()
        assertEquals(CommunityStage.JOINED, d.stage)
        assertEquals(DestinationPauseReason.AWAITING_PERMISSION, d.pause?.reason)
        assertTrue(d.dryRun)
        val snapshot = k.destinations.snapshot(d.id, accountSignedIn = true, accountPaused = false)!!
        assertIs<PlanningDecision.Blocked>(PlanningGate.check(snapshot, clock.instant()))
        assertEquals(JoinOutcome.JOINED, k.repo.lastJoinTry(group.chatId)?.outcome)
    }

    @Test
    fun `a group another account keeps never moves to the joining account`(): Unit = withKit { k ->
        val a = k.account("A")
        val b = k.account("B")
        k.repo.recordJoin(a, found(), JoinAttempt(JoinOutcome.JOINED, "", null), "owner", defaults)
        assertFalse(
            k.destinations.addJoined(b, autopost.core.domain.JoinedChat(-1001, "x", null, CommunityKind.SUPERGROUP), defaults, "owner"),
        )
        assertEquals(a, k.destinations.ownerOf(-1001))
        assertTrue(k.destinations.list(b).isEmpty())
    }

    @Test
    fun `every try counts toward the day, and a flood wait stops joining for the wait plus a day`(): Unit = withKit { k ->
        val a = k.account()
        assertEquals(JoinGate.Allowed, k.repo.joinGate(a, 5))
        k.repo.recordJoin(a, found(-1001), JoinAttempt(JoinOutcome.FAILED, "CHANNEL_PRIVATE", null), "owner", defaults)
        assertIs<JoinGate.TooSoon>(k.repo.joinGate(a, 5))
        clock.advance(Duration.ofMinutes(10))
        k.repo.recordJoin(a, found(-1002), JoinAttempt(JoinOutcome.FLOOD_WAIT, "FLOOD_WAIT_600", 600L), "owner", defaults)
        val stopped = k.repo.joinGate(a, 5)
        assertIs<JoinGate.Stopped>(stopped)
        assertEquals(clock.instant().plusSeconds(600).plus(Duration.ofDays(1)), stopped.until)
        // Requests and failures add no destination.
        assertTrue(k.destinations.list(a).isEmpty())
    }

    @Test
    fun `join tries and sent requests cannot be edited or deleted`(): Unit = withKit { k ->
        val a = k.account()
        k.repo.recordJoin(a, found(), JoinAttempt(JoinOutcome.JOINED, "", null), "owner", defaults)
        assertFailsWith<SQLException> { k.db.driver.execute(null, "UPDATE join_try SET outcome = 'FAILED'", 0) }
        assertFailsWith<SQLException> { k.db.driver.execute(null, "DELETE FROM join_try", 0) }
        val id = k.destinations.list(a).single().id
        k.repo.recordAdminRequest(id, AdminRequestSent(AdminRequestKind.FIRST, "admin", "Hello"), "owner")
        assertFailsWith<SQLException> { k.db.driver.execute(null, "DELETE FROM admin_request", 0) }
    }

    @Test
    fun `one request, one follow-up after 7 days, and the group moves to asked`(): Unit = withKit { k ->
        val a = k.account()
        k.repo.recordJoin(a, found(), JoinAttempt(JoinOutcome.JOINED, "", null), "owner", defaults)
        val id = k.destinations.list(a).single().id
        k.repo.saveDraft(id, AdminRequestDraft("@admin", "Hello"))
        assertEquals(AdminRequestDraft("admin", "Hello"), k.repo.draft(id))
        assertEquals(AdminRequestGate.Allowed(AdminRequestKind.FIRST), k.repo.adminRequestGate(id, accountPaused = false))
        assertEquals(
            AdminRequestRecord.Recorded(AdminRequestKind.FIRST),
            k.repo.recordAdminRequest(id, AdminRequestSent(AdminRequestKind.FIRST, "admin", "Hello"), "owner"),
        )
        assertEquals(CommunityStage.PERMISSION_ASKED, k.destinations.byId(id)!!.stage)
        assertNull(k.repo.draft(id))
        // A second first request is refused, and the follow-up waits 7 days.
        assertIs<AdminRequestRecord.Refused>(
            k.repo.recordAdminRequest(id, AdminRequestSent(AdminRequestKind.FIRST, "admin", "x"), "owner"),
        )
        assertIs<AdminRequestGate.FollowUpAt>(k.repo.adminRequestGate(id, accountPaused = false))
        clock.advance(Duration.ofDays(7))
        assertEquals(AdminRequestGate.Allowed(AdminRequestKind.FOLLOW_UP), k.repo.adminRequestGate(id, accountPaused = false))
        k.repo.recordAdminRequest(id, AdminRequestSent(AdminRequestKind.FOLLOW_UP, "admin", "Again"), "owner")
        assertEquals(AdminRequestGate.AlreadyAsked, k.repo.adminRequestGate(id, accountPaused = false))
        assertEquals(2, k.repo.adminRequests(id).size)
    }

    @Test
    fun `at most 5 requests a day per account, and none while the account is paused`(): Unit = withKit { k ->
        val a = k.account()
        val ids = (1..6).map { n ->
            k.repo.recordJoin(a, found(-1000L - n), JoinAttempt(JoinOutcome.JOINED, "", null), "owner", defaults)
            k.destinations.list(a).single { it.chatId == -1000L - n }.id
        }
        assertEquals(AdminRequestGate.StoppedByPeerFlood, k.repo.adminRequestGate(ids[0], accountPaused = true))
        ids.take(5).forEach { k.repo.recordAdminRequest(it, AdminRequestSent(AdminRequestKind.FIRST, "admin", "Hi"), "owner") }
        assertIs<AdminRequestGate.DailyLimit>(k.repo.adminRequestGate(ids[5], accountPaused = false))
    }

    @Test
    fun `a request Telegram took is recorded even if the group's stage changed meanwhile`(): Unit = withKit { k ->
        val a = k.account()
        k.repo.recordJoin(a, found(), JoinAttempt(JoinOutcome.JOINED), "owner", defaults)
        val id = k.destinations.list(a).single().id
        // Someone marks the group "not allowed" while the request is on its way.
        assertEquals(autopost.core.domain.StageMove.Allowed, k.destinations.setStage(id, CommunityStage.NOT_ALLOWED, "owner"))
        val r = k.repo.recordAdminRequest(id, AdminRequestSent(AdminRequestKind.FIRST, "admin", "Hello"), "owner")
        assertEquals(AdminRequestRecord.Recorded(AdminRequestKind.FIRST, stageMoved = false), r)
        assertEquals(1, k.repo.adminRequests(id).size)
        assertEquals(CommunityStage.NOT_ALLOWED, k.destinations.byId(id)!!.stage, "a no stays a no")
    }
}
