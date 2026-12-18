package autopost.core.data

import autopost.core.domain.BlockReason
import autopost.core.domain.CommunityKind
import autopost.core.domain.CommunityStage
import autopost.core.domain.Defaults
import autopost.core.domain.DestinationPauseReason
import autopost.core.domain.DestinationResume
import autopost.core.domain.JoinedChat
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionProblem
import autopost.core.domain.PermissionRecord
import autopost.core.domain.PermissionState
import autopost.core.domain.PermissionStatus
import autopost.core.domain.PlanningDecision
import autopost.core.domain.PlanningGate
import autopost.core.domain.RuleField
import autopost.core.domain.RuleSet
import autopost.core.domain.SaveChange
import autopost.core.domain.StageMove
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
import kotlin.test.assertTrue

class DestinationRepositoryTest {
    @TempDir
    lateinit var dir: Path

    private val clock = FakeClock()
    private val dhaka = ZoneId.of("Asia/Dhaka")
    private val defaults = NewDestinationDefaults(Defaults.NEW_DESTINATION_RULES, dhaka)

    private class Kit(val db: OpenDatabase, val repo: DestinationRepository, val accounts: AccountRepository, val audit: AuditLog)

    private fun withKit(block: (Kit) -> Unit) = openOk(files(dir), newKey(), clock).use { db ->
        val audit = AuditLog(db.database, clock)
        block(Kit(db, DestinationRepository(db.database, clock, audit), AccountRepository(db.database, clock, audit), audit))
    }

    private fun Kit.account(label: String = "A"): Long = (accounts.add(label, "owner") { "telegram/account-$it" } as Outcome.Ok).value.id

    private fun Kit.syncOne(account: Long, chat: JoinedChat = group(-1001)): Long {
        repo.sync(account, listOf(chat), complete = false, defaults, "owner")
        return repo.list(account).single { it.chatId == chat.chatId }.id
    }

    private fun group(chatId: Long, title: String = "Group $chatId") =
        JoinedChat(chatId, title, "group${-chatId}", CommunityKind.SUPERGROUP)

    private fun yes(terms: RuleSet = RuleSet(maxPostsPerWeek = 2), reviewIn: Duration = Duration.ofDays(30)) = PermissionRecord(
        PermissionStatus.ALLOWED,
        "@admin",
        clock.instant().minusSeconds(60),
        "Screenshot of the admin's reply",
        "Gift cards, no links",
        clock.instant().plus(reviewIn),
        terms,
    )

    private fun no() = PermissionRecord(
        PermissionStatus.NOT_ALLOWED,
        "@admin",
        clock.instant().minusSeconds(60),
        "The admin said no",
        "",
        clock.instant().plus(Duration.ofDays(30)),
        RuleSet(),
    )

    private fun Kit.gate(id: Long) =
        PlanningGate.check(checkNotNull(repo.snapshot(id, accountSignedIn = true, accountPaused = false)), clock.instant())

    @Test
    fun `a joined group starts joined, paused, in dry run, with the defaults, and is never planned`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        val v = checkNotNull(k.repo.byId(id))
        assertEquals(CommunityStage.JOINED, v.stage)
        assertEquals(DestinationPauseReason.AWAITING_PERMISSION, v.pause?.reason)
        assertTrue(v.dryRun)
        assertTrue(v.isMember)
        assertEquals(PermissionState.None, v.permission)
        assertEquals(dhaka, v.timeZone)
        assertEquals(Defaults.NEW_DESTINATION_RULES.without(setOf(RuleField.LANGUAGES)), checkNotNull(k.repo.rules(id)).own)
        val decision = assertIs<PlanningDecision.Blocked>(k.gate(id))
        assertTrue(BlockReason.NO_PERMISSION_RECORD in decision.reasons)
    }

    @Test
    fun `with a valid record, the posting stage and a person's resume, it can be planned`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        assertEquals(Outcome.Ok(Unit), k.repo.recordPermission(id, yes(), "owner"))
        val v = checkNotNull(k.repo.byId(id))
        assertEquals(CommunityStage.POSTING, v.stage)
        assertEquals(DestinationPauseReason.AWAITING_PERMISSION, v.pause?.reason, "a record alone does not start posting")
        assertEquals(DestinationResume.Allowed, k.repo.resume(id, "owner"))
        assertEquals(PlanningDecision.Eligible, k.gate(id))
    }

    @Test
    fun `an incomplete record is refused and changes nothing`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        val bad = yes().copy(proof = " ", terms = RuleSet())
        val result = k.repo.recordPermission(id, bad, "owner")
        assertEquals(
            Outcome.Err(PermissionSaveError.Invalid(setOf(PermissionProblem.MISSING_PROOF, PermissionProblem.MISSING_FREQUENCY))),
            result,
        )
        assertEquals(PermissionState.None, checkNotNull(k.repo.byId(id)).permission)
        assertEquals(DestinationResume.NeedsValidPermission, k.repo.resume(id, "owner"))
    }

    @Test
    fun `an expired review date pauses the destination and it cannot be resumed until a new record`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        k.repo.recordPermission(id, yes(reviewIn = Duration.ofDays(1)), "owner")
        k.repo.resume(id, "owner")
        assertEquals(PlanningDecision.Eligible, k.gate(id))

        clock.advance(Duration.ofDays(2))
        assertEquals(1, k.repo.pauseReviewsDue("app"))
        assertEquals(0, k.repo.pauseReviewsDue("app"), "already paused for this")
        val v = checkNotNull(k.repo.byId(id))
        assertEquals(DestinationPauseReason.REVIEW_DUE, v.pause?.reason)
        assertIs<PermissionState.ReviewDue>(v.permission)
        assertEquals(DestinationResume.NeedsValidPermission, k.repo.resume(id, "owner"))
        val blocked = assertIs<PlanningDecision.Blocked>(k.gate(id))
        assertTrue(BlockReason.PERMISSION_REVIEW_DUE in blocked.reasons)

        // A new record (a new version) lets a person resume it.
        k.repo.recordPermission(id, yes(), "owner")
        assertEquals(DestinationResume.Allowed, k.repo.resume(id, "owner"))
    }

    @Test
    fun `a no stops the destination, pauses it, and the app never moves it back to asking`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        k.repo.recordPermission(id, no(), "owner")
        val v = checkNotNull(k.repo.byId(id))
        assertEquals(CommunityStage.NOT_ALLOWED, v.stage)
        assertEquals(DestinationPauseReason.NOT_ALLOWED, v.pause?.reason)
        assertEquals(StageMove.NotInTable, k.repo.setStage(id, CommunityStage.PERMISSION_ASKED, "owner"))
        assertEquals(DestinationResume.NeedsValidPermission, k.repo.resume(id, "owner"))
    }

    @Test
    fun `posting cannot be chosen without a valid record`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        assertEquals(StageMove.NeedsPermission, k.repo.setStage(id, CommunityStage.POSTING, "owner"))
        assertEquals(StageMove.Allowed, k.repo.setStage(id, CommunityStage.PERMISSION_ASKED, "owner"))
        assertEquals(CommunityStage.PERMISSION_ASKED, checkNotNull(k.repo.byId(id)).stage)
    }

    @Test
    fun `a value above a ceiling is saved as the ceiling, and the admin's fields are locked`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        val saved = checkNotNull(k.repo.saveOwnRules(id, RuleSet(maxPostsPerDay = 5, minGapHours = 48), "owner"))
        assertEquals(mapOf(RuleField.MAX_POSTS_PER_DAY to SaveChange.CLAMPED_TO_CEILING), saved.changes)
        assertEquals(1, checkNotNull(k.repo.rules(id)).own.maxPostsPerDay, "stored as the ceiling")
        assertEquals(48, checkNotNull(k.repo.rules(id)).effective.minGapHours)

        // The admin allowed three a day and said no links: those fields follow the admin and cannot be set here.
        k.repo.recordPermission(id, yes(terms = RuleSet(maxPostsPerDay = 3, linksAllowed = false)), "owner")
        val rules = checkNotNull(k.repo.rules(id))
        assertEquals(setOf(RuleField.MAX_POSTS_PER_DAY, RuleField.LINKS_ALLOWED), rules.locked)
        assertEquals(3, rules.effective.maxPostsPerDay)
        val second = checkNotNull(k.repo.saveOwnRules(id, RuleSet(maxPostsPerDay = 9, linksAllowed = true), "owner"))
        assertEquals(SaveChange.LOCKED_BY_ADMIN, second.changes[RuleField.LINKS_ALLOWED])
        assertEquals(false, checkNotNull(k.repo.rules(id)).effective.linksAllowed)
    }

    @Test
    fun `a preset shows through when the destination's own values are cleared`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        val preset = k.repo.savePreset("Weekend only", RuleSet(maxPostsPerWeek = 2, maxPostsPerDay = 4), "owner")
        assertEquals(1, preset.rules.maxPostsPerDay, "presets obey the ceilings too")
        k.repo.usePreset(id, "Weekend only", clearOwn = true, actor = "owner")
        val rules = checkNotNull(k.repo.rules(id))
        assertEquals(2, rules.effective.maxPostsPerWeek)
        assertEquals(Defaults.NEW_DESTINATION_RULES.minGapHours, rules.effective.minGapHours, "fields the preset leaves out fall back")
        assertEquals("Weekend only", checkNotNull(k.repo.byId(id)).presetName)
    }

    @Test
    fun `sync updates names, leaves another account's group alone and marks a left group`(): Unit = withKit { k ->
        val a = k.account("A")
        val b = k.account("B")
        k.repo.sync(a, listOf(group(-1001), group(-1002)), complete = true, defaults, "owner")

        val report = k.repo.sync(b, listOf(group(-1001, "Seen by B")), complete = true, defaults, "owner")
        assertEquals(SyncReport(ownedByOtherAccount = 1), report)
        assertEquals(a, k.repo.list().single { it.chatId == -1001L }.accountId, "a group never moves to another account")

        val again = k.repo.sync(a, listOf(group(-1001, "Renamed")), complete = true, defaults, "owner")
        assertEquals(SyncReport(updated = 1, notAMember = 1), again)
        val left = k.repo.list(a).single { it.chatId == -1002L }
        assertFalse(left.isMember)
        assertEquals(DestinationPauseReason.NOT_A_MEMBER, left.pause?.reason)
        assertEquals("Renamed", k.repo.list(a).single { it.chatId == -1001L }.title)

        // A partial read never marks anything as left.
        val partial = k.repo.sync(a, emptyList(), complete = false, defaults, "owner")
        assertEquals(SyncReport(), partial)
    }

    @Test
    fun `an upgraded basic group moves its record, permission and rules to the new supergroup`(): Unit = withKit { k ->
        val a = k.account()
        val basic = JoinedChat(-555, "Old group", null, CommunityKind.BASIC_GROUP)
        val id = k.syncOne(a, basic)
        k.repo.recordPermission(id, yes(), "owner")
        k.repo.saveOwnRules(id, RuleSet(minGapHours = 72), "owner")

        val upgraded = basic.copy(upgradedToChatId = -1009999)
        val newChat = JoinedChat(-1009999, "Old group", "oldgroup", CommunityKind.SUPERGROUP)
        val report = k.repo.sync(a, listOf(upgraded, newChat), complete = true, defaults, "owner")
        assertEquals(1, report.moved)
        assertEquals(0, report.added)
        val moved = checkNotNull(k.repo.byId(id))
        assertEquals(-1009999L, moved.chatId)
        assertEquals(CommunityKind.SUPERGROUP, moved.kind)
        assertIs<PermissionState.Valid>(moved.permission)
        assertEquals(72, checkNotNull(k.repo.rules(id)).effective.minGapHours)
        assertEquals(1, k.repo.list(a).size)
    }

    @Test
    fun `a pause keeps its reason unless a more serious one arrives`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        k.repo.pause(id, "owner")
        assertEquals(DestinationPauseReason.OWNER, checkNotNull(k.repo.byId(id)).pause?.reason)
        k.repo.recordPermission(id, no(), "owner")
        assertEquals(DestinationPauseReason.NOT_ALLOWED, checkNotNull(k.repo.byId(id)).pause?.reason)
        k.repo.pause(id, "owner")
        assertEquals(DestinationPauseReason.NOT_ALLOWED, checkNotNull(k.repo.byId(id)).pause?.reason)
    }

    @Test
    fun `permission records and their terms are never edited or deleted`(): Unit = withKit { k ->
        val id = k.syncOne(k.account())
        k.repo.recordPermission(id, yes(), "owner")
        for (sql in listOf(
            "UPDATE permission SET status = 'ALLOWED'",
            "DELETE FROM permission",
            "UPDATE permission_term SET rule_value = '9'",
            "DELETE FROM permission_term",
        )) {
            assertFailsWith<SQLException>(sql) { k.db.driver.execute(null, sql, 0) }
        }
        assertIs<PermissionState.Valid>(checkNotNull(k.repo.byId(id)).permission)
        assertTrue(k.audit.recent(50).any { it.action == "permission.recorded" })
    }
}
