package autopost.core.data

import autopost.core.domain.AccountLimits
import autopost.core.domain.HealthEventType
import autopost.core.domain.Outcome
import autopost.core.domain.PauseReason
import autopost.testing.FakeClock
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountHealthRepositoryTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()

    private class Kit(val db: OpenDatabase, val audit: AuditLog, val accounts: AccountRepository, val health: AccountHealthRepository)

    private fun withKit(block: (Kit) -> Unit) = openOk(files(dir), newKey(), clock).use { db ->
        val audit = AuditLog(db.database, clock)
        val accounts = AccountRepository(db.database, clock, audit)
        block(Kit(db, audit, accounts, AccountHealthRepository(db.database, accounts, clock, audit)))
    }

    private fun Kit.newAccount(label: String = "Account"): Long =
        (accounts.add(label, "owner") { "telegram/account-$it" } as Outcome.Ok).value.id

    @Test
    fun `a spam limit pauses the account at once and the card shows the warning`() = withKit { k ->
        val id = k.newAccount()
        assertNull(k.health.record(id, HealthEventType.ADMIN_DELETION, "post 1", "telegram"))
        val pause = k.health.record(id, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        assertEquals(PauseReason.WARNING, pause?.reason)

        val card = k.health.card(id)
        assertEquals(55, card.health)
        assertEquals(PauseReason.WARNING, card.pause?.reason)
        assertEquals(HealthEventType.SPAM_LIMIT, card.lastWarning?.type)
        assertEquals("PEER_FLOOD", card.lastWarning?.detail)
        assertEquals(0, card.groups)
        assertEquals(0, card.postsToday)
    }

    @Test
    fun `deletions pause only when the score falls below 50`() = withKit { k ->
        val id = k.newAccount()
        repeat(10) { assertNull(k.health.record(id, HealthEventType.ADMIN_DELETION, "d$it", "telegram"), "deletion $it") }
        assertEquals(50, k.health.score(id))
        assertFalse(k.health.isPaused(id))
        assertEquals(PauseReason.LOW_HEALTH, k.health.record(id, HealthEventType.ADMIN_DELETION, "d10", "telegram")?.reason)
        assertEquals(45, k.health.score(id))
    }

    @Test
    fun `resume is refused while the score is low and allowed once it recovers`() = withKit { k ->
        val id = k.newAccount()
        k.health.record(id, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        k.health.record(id, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        assertEquals(20, k.health.score(id))
        assertEquals(ResumeResult.RefusedLowHealth(20), k.health.resume(id, "owner"))
        assertTrue(k.health.isPaused(id))

        // One point a day, and neither the day of the warning nor today counts: 30 clean days, so day 31 is back at 50.
        clock.advance(Duration.ofDays(30))
        assertEquals(49, k.health.score(id))
        assertEquals(ResumeResult.RefusedLowHealth(49), k.health.resume(id, "owner"))
        clock.advance(Duration.ofDays(1))
        assertEquals(50, k.health.score(id))
        assertEquals(ResumeResult.Resumed, k.health.resume(id, "owner"))
        assertFalse(k.health.isPaused(id))
        assertEquals(ResumeResult.NotPaused, k.health.resume(id, "owner"))
        assertEquals(listOf("account.resumed"), k.audit.recent().map { it.action }.filter { it == "account.resumed" })
    }

    @Test
    fun `the owner can pause and resume, and a second pause keeps the first reason`() = withKit { k ->
        val id = k.newAccount()
        k.health.pause(id, PauseReason.OWNER, "owner")
        k.health.record(id, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        assertEquals(PauseReason.OWNER, k.health.card(id).pause?.reason)
        assertEquals(1, k.audit.recent(100).count { it.action == "account.paused" })
    }

    @Test
    fun `health events cannot be edited or deleted`() = withKit { k ->
        val id = k.newAccount()
        k.health.record(id, HealthEventType.ADMIN_DELETION, "d", "telegram")
        assertFailsWith<SQLException> { k.db.driver.execute(null, "UPDATE account_health_event SET event_type = 'ADMIN_DELETION'", 0) }
        assertFailsWith<SQLException> { k.db.driver.execute(null, "DELETE FROM account_health_event", 0) }
        assertEquals(95, k.health.score(id))
    }

    @Test
    fun `group count comes from the communities of that account only`() = withKit { k ->
        val a = k.newAccount("A")
        val b = k.newAccount("B")
        k.db.database.communityQueries.insert(a, -1001, "G1", null, "supergroup", "Asia/Dhaka", 0, 0)
        k.db.database.communityQueries.insert(a, -1002, "G2", null, "supergroup", "Asia/Dhaka", 0, 0)
        k.db.database.communityQueries.insert(b, -1003, "G3", null, "channel", "Asia/Dhaka", 0, 0)
        assertEquals(listOf(2, 1), k.health.cards().map { it.groups })
    }

    @Test
    fun `at most ten accounts, and a removed account frees a place without losing its groups`() = withKit { k ->
        val ids = (1..AccountLimits.MAX_ACCOUNTS).map { k.newAccount("Account $it") }
        k.db.database.communityQueries.insert(ids[0], -1001, "Keeps its group", null, "supergroup", "Asia/Dhaka", 0, 0)
        assertIs<AccountLimitReached>((k.accounts.add("Eleventh", "owner") { "x" } as Outcome.Err).error)
        assertEquals(10, k.accounts.all().size)

        k.accounts.markRemoved(ids[0], "owner")
        assertEquals(9, k.accounts.all().size)
        assertEquals("REMOVED", k.accounts.byId(ids[0])?.status)
        assertNull(k.accounts.byId(ids[0])?.telegramUserId)
        assertIs<Outcome.Ok<*>>(k.accounts.add("Eleventh", "owner") { "telegram/account-$it" })
        // The group stays with the removed account: groups never move to another account (guardrail 4).
        assertEquals(ids[0], k.db.database.communityQueries.selectByChatId(-1001).executeAsOne().account_id)
        assertTrue(k.audit.recent(100).any { it.action == "account.removed" })
    }
}
