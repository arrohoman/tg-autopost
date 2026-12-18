package autopost.core.domain

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Properties of the rules engine over many random rule sets (PLAN.md Sprint 4 tests). */
class RulesPropertyTest {
    private val runs = 3_000

    @Test
    fun `the result is never looser than the ceilings, the admin's word, or the chosen values the admin's word leaves open`() {
        val gen = RuleGen(seed = 4)
        repeat(runs) {
            val preset = gen.ruleSet()
            val own = gen.ruleSet()
            val admin = if (gen.random.nextBoolean()) gen.ruleSet() else null
            val chosen = RulesEngine.chosen(Defaults.NEW_DESTINATION_RULES, preset, own)
            val result = RulesEngine.resolve(chosen, admin)
            val locked = RulesEngine.lockedFields(admin)
            assertTrue(RulesEngine.isAtLeastAsStrict(result, chosen.without(locked)), "looser than chosen: $chosen -> $result")
            assertTrue(RulesEngine.isAtLeastAsStrict(result, own.without(locked)), "looser than the destination's own values")
            admin?.let { assertTrue(RulesEngine.isAtLeastAsStrict(result, it), "looser than the admin's word: $it -> $result") }
            assertTrue(RulesEngine.isAtLeastAsStrict(result, Ceilings.forDestination(admin)), "looser than a ceiling")
        }
    }

    @Test
    fun `strictest is order-free and repeating it changes nothing`() {
        val gen = RuleGen(seed = 7)
        repeat(runs) {
            val a = gen.ruleSet()
            val b = gen.ruleSet()
            val c = gen.ruleSet()
            assertEquals(RulesEngine.strictest(a, b), RulesEngine.strictest(b, a))
            assertEquals(RulesEngine.strictest(RulesEngine.strictest(a, b), c), RulesEngine.strictest(a, RulesEngine.strictest(b, c)))
            assertEquals(RulesEngine.strictest(a, a), a)
        }
    }

    @Test
    fun `what is saved never passes a ceiling, never touches a locked field, and resolves the same`() {
        val gen = RuleGen(seed = 11)
        repeat(runs) {
            val own = gen.ruleSet()
            val admin = if (gen.random.nextBoolean()) gen.ruleSet() else null
            val saved = RulesEngine.toSave(own, admin)
            val ceiling = Ceilings.forDestination(admin)
            assertEquals(saved.rules, RulesEngine.strictest(saved.rules, ceiling).only(saved.rules.fields), "saved above a ceiling")
            assertTrue((saved.rules.fields intersect RulesEngine.lockedFields(admin)).isEmpty(), "saved a locked field")
            // Saving clamps but never changes what the destination ends up with.
            val before = RulesEngine.resolve(RulesEngine.chosen(Defaults.NEW_DESTINATION_RULES, null, own), admin)
            val after = RulesEngine.resolve(RulesEngine.chosen(Defaults.NEW_DESTINATION_RULES, null, saved.rules), admin)
            assertEquals(before, after)
        }
    }

    @Test
    fun `a destination without a permission record is never planned, whatever else is true`() {
        val gen = RuleGen(seed = 13)
        val now = Instant.parse("2026-12-18T10:00:00Z")
        repeat(runs) {
            val snapshot = DestinationSnapshot(
                stage = CommunityStage.entries.random(gen.random),
                paused = gen.random.nextBoolean(),
                permission = null,
                accountSignedIn = gen.random.nextBoolean(),
                accountPaused = gen.random.nextBoolean(),
                rules = RulesEngine.resolve(gen.ruleSet(), null),
            )
            val decision = PlanningGate.check(snapshot, now)
            assertIs<PlanningDecision.Blocked>(decision)
            assertTrue(BlockReason.NO_PERMISSION_RECORD in decision.reasons)
        }
    }

    @Test
    fun `only a fully ready destination is eligible`() {
        val now = Instant.parse("2026-12-18T10:00:00Z")
        val record = PermissionRecord(
            PermissionStatus.ALLOWED,
            "@admin",
            now.minusSeconds(60),
            "message",
            "gift cards",
            now.plusSeconds(86_400),
            RuleSet(maxPostsPerDay = 1),
        )
        val ready = DestinationSnapshot(CommunityStage.POSTING, false, record, true, false, RulesEngine.resolve(RuleSet(), record.terms))
        assertEquals(PlanningDecision.Eligible, PlanningGate.check(ready, now))
        assertEquals(PlanningDecision.Blocked(setOf(BlockReason.PERMISSION_REVIEW_DUE)), PlanningGate.check(ready, now.plusSeconds(86_400)))
        assertEquals(PlanningDecision.Blocked(setOf(BlockReason.DESTINATION_PAUSED)), PlanningGate.check(ready.copy(paused = true), now))
    }
}
