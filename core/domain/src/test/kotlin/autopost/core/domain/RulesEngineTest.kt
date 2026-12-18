package autopost.core.domain

import java.time.DayOfWeek
import java.time.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RulesEngineTest {
    @Test
    fun `a new destination gets the confirmed defaults`() {
        val r = RulesEngine.resolve(RuleSet(), adminTerms = null)
        assertEquals(1, r.maxPostsPerDay)
        assertEquals(4, r.maxPostsPerWeek)
        assertEquals(24, r.minGapHours)
        assertEquals(PostType.entries.toSet(), r.postTypes)
        assertEquals(DailyHours.between(LocalTime.of(10, 0), LocalTime.of(21, 0)), r.hours)
        assertEquals(DayOfWeek.entries.toSet(), r.days)
        assertEquals(null, r.languages)
        assertEquals(false, r.linksAllowed)
        assertEquals(ApprovalMode.EVERY_POST, r.approvalMode)
    }

    @Test
    fun `one post a day per group unless the admin allowed more`() {
        assertEquals(1, RulesEngine.resolve(RuleSet(maxPostsPerDay = 3), adminTerms = null).maxPostsPerDay)
        assertEquals(3, RulesEngine.resolve(RuleSet(maxPostsPerDay = 3), adminTerms = RuleSet(maxPostsPerDay = 3)).maxPostsPerDay)
        // The admin's word decides the field: the default of one does not cancel an admin's "three a day".
        assertEquals(3, RulesEngine.resolve(RuleSet(), adminTerms = RuleSet(maxPostsPerDay = 3)).maxPostsPerDay)
        assertEquals(3, RulesEngine.resolve(RuleSet(maxPostsPerDay = 2), adminTerms = RuleSet(maxPostsPerDay = 3)).maxPostsPerDay)
        assertEquals(3, RulesEngine.resolve(RuleSet(maxPostsPerDay = 9), adminTerms = RuleSet(maxPostsPerDay = 3)).maxPostsPerDay)
    }

    @Test
    fun `a value above a ceiling is saved as the ceiling`() {
        val save = RulesEngine.toSave(RuleSet(maxPostsPerDay = 5, maxPostsPerWeek = 10), adminTerms = null)
        assertEquals(1, save.rules.maxPostsPerDay)
        assertEquals(10, save.rules.maxPostsPerWeek, "no ceiling on the week: kept as typed")
        assertEquals(mapOf(RuleField.MAX_POSTS_PER_DAY to SaveChange.CLAMPED_TO_CEILING), save.changes)

        val withAdmin = RulesEngine.toSave(RuleSet(maxPostsPerDay = 5), adminTerms = RuleSet(maxPostsPerWeek = 3))
        assertEquals(1, withAdmin.rules.maxPostsPerDay, "the admin did not allow more than one a day")
    }

    @Test
    fun `the admin's word locks its fields and they are not saved from the Rules tab`() {
        val admin = RuleSet(maxPostsPerWeek = 2, linksAllowed = false)
        assertEquals(setOf(RuleField.MAX_POSTS_PER_WEEK, RuleField.LINKS_ALLOWED), RulesEngine.lockedFields(admin))
        val save = RulesEngine.toSave(RuleSet(maxPostsPerWeek = 7, linksAllowed = true, minGapHours = 48), admin)
        assertEquals(RuleSet(minGapHours = 48), save.rules)
        assertEquals(SaveChange.LOCKED_BY_ADMIN, save.changes[RuleField.MAX_POSTS_PER_WEEK])
        assertEquals(SaveChange.LOCKED_BY_ADMIN, save.changes[RuleField.LINKS_ALLOWED])
        // Effective values follow the admin.
        val effective = RulesEngine.resolve(RuleSet(maxPostsPerWeek = 7, linksAllowed = true), admin)
        assertEquals(2, effective.maxPostsPerWeek)
        assertEquals(false, effective.linksAllowed)
    }

    @Test
    fun `defaults, then a preset, then the destination's own values`() {
        val preset = RuleSet(maxPostsPerWeek = 2, days = setOf(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY))
        val own = RuleSet(maxPostsPerWeek = 1)
        val chosen = RulesEngine.chosen(Defaults.NEW_DESTINATION_RULES, preset, own)
        assertEquals(1, chosen.maxPostsPerWeek)
        assertEquals(setOf(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY), chosen.days)
        assertEquals(24, chosen.minGapHours)
    }

    @Test
    fun `strictest wins field by field`() {
        val a =
            RuleSet(
                maxPostsPerDay = 2,
                minGapHours = 12,
                linksAllowed = true,
                postingMode = PostingMode.AUTOMATIC,
                languages = setOf("en", "bn"),
            )
        val b =
            RuleSet(
                maxPostsPerDay = 3,
                minGapHours = 24,
                linksAllowed = false,
                postingMode = PostingMode.ASSISTED,
                languages = setOf("bn", "hi"),
            )
        val s = RulesEngine.strictest(a, b)
        assertEquals(2, s.maxPostsPerDay)
        assertEquals(24, s.minGapHours)
        assertEquals(false, s.linksAllowed)
        assertEquals(PostingMode.ASSISTED, s.postingMode)
        assertEquals(setOf("bn"), s.languages)
    }

    @Test
    fun `rules that allow nothing are recognised`() {
        assertTrue(RulesEngine.resolve(RuleSet(postTypes = emptySet()), null).allowsNothing())
        assertTrue(RulesEngine.resolve(RuleSet(hours = DailyHours.NEVER), null).allowsNothing())
        assertTrue(RulesEngine.resolve(RuleSet(maxPostsPerWeek = 0), null).allowsNothing())
        assertTrue(!RulesEngine.resolve(RuleSet(), null).allowsNothing())
    }
}
