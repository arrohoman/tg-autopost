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
    fun `a spam limit pauses the account at once and the card shows the warning`(): Unit = withKit { k ->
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
    fun `deletions pause only when the score falls below 50`(): Unit = withKit { k ->
        val id = k.newAccount()
        repeat(10) { assertNull(k.health.record(id, HealthEventType.ADMIN_DELETION, "d$it", "telegram"), "deletion $it") }
        assertEquals(50, k.health.score(id))
        assertFalse(k.health.isPaused(id))
        assertEquals(PauseReason.LOW_HEALTH, k.health.record(id, HealthEventType.ADMIN_DELETION, "d10", "telegram")?.reason)
        assertEquals(45, k.health.score(id))
    }

    @Test
    fun `resume is refused while the score is low and allowed once it recovers`(): Unit = withKit { k ->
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
    fun `a pause by the owner gives way to a real reason, and other pauses keep their first reason`(): Unit = withKit { k ->
        val id = k.newAccount()
        k.health.pause(id, PauseReason.OWNER, "owner")
        k.health.record(id, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        assertEquals(PauseReason.WARNING, k.health.card(id).pause?.reason)
        assertTrue(k.audit.recent(100).any { it.action == "account.pause_reason_changed" && it.detail == "OWNER to WARNING" })

        k.health.pause(id, PauseReason.OWNER, "owner")
        assertEquals(PauseReason.WARNING, k.health.card(id).pause?.reason, "the owner cannot hide a warning again")
        assertEquals(1, k.audit.recent(100).count { it.action == "account.paused" })
    }

    @Test
    fun `health events cannot be edited or deleted`(): Unit = withKit { k ->
        val id = k.newAccount()
        k.health.record(id, HealthEventType.ADMIN_DELETION, "d", "telegram")
        assertFailsWith<SQLException> { k.db.driver.execute(null, "UPDATE account_health_event SET event_type = 'ADMIN_DELETION'", 0) }
        assertFailsWith<SQLException> { k.db.driver.execute(null, "DELETE FROM account_health_event", 0) }
        assertEquals(95, k.health.score(id))
    }

    @Test
    fun `group count comes from the communities of that account only`(): Unit = withKit { k ->
        val a = k.newAccount("A")
        val b = k.newAccount("B")
        k.db.database.communityQueries.insert(a, -1001, "G1", null, "supergroup", "Asia/Dhaka", 0, 0)
        k.db.database.communityQueries.insert(a, -1002, "G2", null, "supergroup", "Asia/Dhaka", 0, 0)
        k.db.database.communityQueries.insert(b, -1003, "G3", null, "channel", "Asia/Dhaka", 0, 0)
        assertEquals(listOf(2, 1), k.health.cards().map { it.groups })
    }

    @Test
    fun `at most ten accounts, and a removed account frees a place without losing its groups`(): Unit = withKit { k ->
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

    private fun Kit.signedInAs(id: Long, telegramUser: Long): LinkResult = health.linkTelegramUser(id, telegramUser, "telegram")

    @Test
    fun `removing and adding the same Telegram account again does not clear its warning or its pause`(): Unit = withKit { k ->
        val first = k.newAccount("First")
        assertEquals(LinkResult.Linked(inheritedFrom = null), k.signedInAs(first, 777))
        k.health.record(first, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        k.health.record(first, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        assertEquals(ResumeResult.RefusedLowHealth(20), k.health.resume(first, "owner"))

        k.accounts.markRemoved(first, "owner")
        val again = k.newAccount("Again")
        assertEquals(100, k.health.score(again), "a new slot starts clean until Telegram says who it is")
        assertEquals(LinkResult.Linked(inheritedFrom = first), k.signedInAs(again, 777))

        val card = k.health.card(again)
        assertEquals(20, card.health)
        assertEquals(PauseReason.WARNING, card.pause?.reason)
        assertEquals(HealthEventType.SPAM_LIMIT, card.lastWarning?.type)
        assertEquals(ResumeResult.RefusedLowHealth(20), k.health.resume(again, "owner"))
        assertTrue(k.audit.recent(100).any { it.action == "account.health_inherited" })
        // The removed slot's own history is untouched.
        assertEquals(20, k.health.score(first))
    }

    @Test
    fun `linking the same user again does not copy history twice`(): Unit = withKit { k ->
        val first = k.newAccount()
        k.signedInAs(first, 5)
        k.health.record(first, HealthEventType.ADMIN_DELETION, "d", "telegram")
        k.accounts.markRemoved(first, "owner")
        val again = k.newAccount()
        k.signedInAs(again, 5)
        k.signedInAs(again, 5)
        assertEquals(95, k.health.score(again))
        assertEquals(5L, k.accounts.byId(again)?.telegramUserId)
    }

    @Test
    fun `one Telegram account never holds two slots`(): Unit = withKit { k ->
        val a = k.newAccount("A")
        val b = k.newAccount("B")
        assertEquals(LinkResult.Linked(null), k.signedInAs(a, 42))
        assertEquals(LinkResult.Duplicate(existingAccountId = a), k.signedInAs(b, 42))
        assertNull(k.accounts.byId(b)?.telegramUserId)
        assertEquals(PauseReason.DUPLICATE_ACCOUNT, k.health.card(b).pause?.reason)
        assertEquals(1, k.accounts.all().count { it.telegramUserId == 42L })
    }

    @Test
    fun `a removed account cannot be revived by a late update`(): Unit = withKit { k ->
        val id = k.newAccount()
        k.signedInAs(id, 9)
        k.accounts.markRemoved(id, "owner")
        k.accounts.setStatus(id, "SIGNED_OUT", "telegram")
        k.accounts.setTelegramUserId(id, 9)
        assertEquals(LinkResult.AccountRemoved, k.signedInAs(id, 9))
        assertEquals("REMOVED", k.accounts.byId(id)?.status)
        assertNull(k.accounts.byId(id)?.telegramUserId)
    }

    @Test
    fun `status changes follow the table`(): Unit = withKit { k ->
        val id = k.newAccount()
        k.accounts.setStatus(id, "READY", "telegram")
        k.accounts.setStatus(id, "NEW", "telegram")
        assertEquals("READY", k.accounts.byId(id)?.status, "nothing goes back to NEW")
        k.accounts.setStatus(id, "NOT_A_STATUS", "telegram")
        assertEquals("READY", k.accounts.byId(id)?.status)
        k.accounts.setStatus(id, "SIGNED_OUT_ELSEWHERE", "telegram")
        assertEquals("SIGNED_OUT_ELSEWHERE", k.accounts.byId(id)?.status)
    }

    @Test
    fun `a slot cannot switch to another Telegram account to shake off a warning`(): Unit = withKit { k ->
        val slot1 = k.newAccount("Slot 1")
        assertEquals(LinkResult.Linked(null), k.signedInAs(slot1, 111))
        k.health.record(slot1, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        k.health.record(slot1, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")

        // The same slot signed in as someone else: refused, paused, and still tied to the first user.
        assertEquals(LinkResult.DifferentUser(expected = 111), k.signedInAs(slot1, 222))
        assertEquals(111L, k.accounts.byId(slot1)?.telegramUserId)
        assertEquals(PauseReason.DIFFERENT_USER, k.health.card(slot1).pause?.reason)

        // So user 111 is still found in slot 1 when it turns up again in a new slot: a duplicate, not a clean start.
        val slot2 = k.newAccount("Slot 2")
        assertEquals(LinkResult.Duplicate(existingAccountId = slot1), k.signedInAs(slot2, 111))
        assertEquals(PauseReason.DUPLICATE_ACCOUNT, k.health.card(slot2).pause?.reason)
        assertEquals(20, k.health.score(slot1))
    }

    @Test
    fun `a duplicate or a slot with another user cannot be resumed, whatever its score`(): Unit = withKit { k ->
        val a = k.newAccount("A")
        val b = k.newAccount("B")
        k.signedInAs(a, 42)
        k.signedInAs(b, 42)
        assertEquals(100, k.health.score(b))
        assertEquals(ResumeResult.RefusedAccountConflict(PauseReason.DUPLICATE_ACCOUNT), k.health.resume(b, "owner"))
        assertTrue(k.health.isPaused(b))

        k.signedInAs(a, 43)
        assertEquals(ResumeResult.RefusedAccountConflict(PauseReason.DIFFERENT_USER), k.health.resume(a, "owner"))
    }

    @Test
    fun `an inherited warning pause overrides an owner pause set on the new slot`(): Unit = withKit { k ->
        val first = k.newAccount("First")
        k.signedInAs(first, 9)
        k.health.record(first, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        k.accounts.markRemoved(first, "owner")

        val again = k.newAccount("Again")
        k.health.pause(again, PauseReason.OWNER, "owner")
        k.signedInAs(again, 9)
        assertEquals(PauseReason.WARNING, k.health.card(again).pause?.reason, "the owner's pause must not hide the warning")
    }

    @Test
    fun `a warning replaces a weaker reason such as a low score or an ended session`(): Unit = withKit { k ->
        val id = k.newAccount()
        k.health.pause(id, PauseReason.SESSION_ENDED, "telegram")
        k.health.record(id, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        assertEquals(PauseReason.WARNING, k.health.card(id).pause?.reason)
        // And a weaker reason never takes over from the warning.
        k.health.pause(id, PauseReason.SESSION_ENDED, "telegram")
        k.health.pause(id, PauseReason.OWNER, "owner")
        assertEquals(PauseReason.WARNING, k.health.card(id).pause?.reason)
    }

    @Test
    fun `a wrong-account pause belongs to the slot, so removing it and adding the account again is not locked out`(): Unit = withKit { k ->
        val slot1 = k.newAccount("Slot 1")
        k.signedInAs(slot1, 111)
        k.signedInAs(slot1, 222) // someone signed it in as another account: DIFFERENT_USER
        assertEquals(PauseReason.DIFFERENT_USER, k.health.card(slot1).pause?.reason)

        // The screen says: remove it, and add the account again if needed.
        k.accounts.markRemoved(slot1, "owner")
        val slot2 = k.newAccount("Slot 2")
        assertEquals(LinkResult.Linked(inheritedFrom = slot1), k.signedInAs(slot2, 111))

        assertEquals(null, k.health.card(slot2).pause, "the wrong-account pause is about the old slot, not about the account")
        assertEquals(100, k.health.score(slot2))
    }

    @Test
    fun `a duplicate that is no longer a copy waits for a person instead of staying locked`(): Unit = withKit { k ->
        val original = k.newAccount("Original")
        val copy = k.newAccount("Copy")
        k.signedInAs(original, 42)
        k.signedInAs(copy, 42)
        assertEquals(PauseReason.DUPLICATE_ACCOUNT, k.health.card(copy).pause?.reason)

        k.accounts.markRemoved(original, "owner")
        // The copy signs in again at the next start and now links cleanly.
        assertEquals(LinkResult.Linked(inheritedFrom = original), k.signedInAs(copy, 42))

        assertEquals(PauseReason.OWNER, k.health.card(copy).pause?.reason, "still paused: only a person resumes")
        assertTrue(k.audit.recent(100).any { it.action == "account.conflict_cleared" })
        assertEquals(ResumeResult.Resumed, k.health.resume(copy, "owner"))
    }

    @Test
    fun `a warning is still inherited when the removed slot also had a conflict`(): Unit = withKit { k ->
        val first = k.newAccount("First")
        k.signedInAs(first, 7)
        k.health.record(first, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        k.signedInAs(first, 8) // WARNING first, then a different user: the conflict outranks it on the old slot
        k.accounts.markRemoved(first, "owner")

        val again = k.newAccount("Again")
        k.signedInAs(again, 7)
        assertEquals(
            PauseReason.WARNING,
            k.health.card(again).pause?.reason,
            "the account's warning survives; the slot's conflict does not",
        )
        assertEquals(60, k.health.score(again))
    }

    @Test
    fun `a warning hidden under a conflict comes back when the conflict clears`(): Unit = withKit { k ->
        val slot = k.newAccount()
        k.signedInAs(slot, 7)
        k.health.record(slot, HealthEventType.SPAM_LIMIT, "PEER_FLOOD", "telegram")
        k.signedInAs(slot, 8)
        assertEquals(PauseReason.DIFFERENT_USER, k.health.card(slot).pause?.reason)
        assertEquals(PauseReason.WARNING, k.health.card(slot).pause?.previous)

        // Its own account signs in again: the conflict is over, the warning is not.
        k.signedInAs(slot, 7)
        assertEquals(PauseReason.WARNING, k.health.card(slot).pause?.reason)
        assertEquals(null, k.health.card(slot).pause?.previous)
    }
}
