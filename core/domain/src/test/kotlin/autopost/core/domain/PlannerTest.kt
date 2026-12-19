package autopost.core.domain

import autopost.core.domain.kit.tableProblems
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.IsoFields
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlannerTest {
    private val start = Instant.parse("2026-12-21T00:00:00Z") // a Monday

    private fun rules(perDay: Int = 1, perWeek: Int = 4, gapHours: Int = 24, from: Int = 10, links: Boolean = false) = RulesEngine.resolve(
        RuleSet(
            maxPostsPerDay = perDay,
            maxPostsPerWeek = perWeek,
            minGapHours = gapHours,
            hours = DailyHours.between(LocalTime.of(from, 0), LocalTime.of(CLOSE_HOUR, 0)),
            linksAllowed = links,
        ),
        // The admin's word allows more than one a day where a test needs it.
        adminTerms = if (perDay > 1) RuleSet(maxPostsPerDay = perDay) else null,
    )

    @Test
    fun `the post state table is sound and every waiting state has a time limit`() {
        val m = PostStates.machine
        assertEquals(emptyList(), m.tableProblems())
        assertFalse(m.canMove(PostState.SENT, PostState.SENDING), "a sent post is never sent again")
        assertFalse(m.canMove(PostState.UNKNOWN, PostState.SENDING), "an unknown send is checked, never resent (guardrail 13)")
        assertFalse(m.canMove(PostState.FAILED, PostState.SENDING), "an error never retries blindly")
        assertFalse(m.canMove(PostState.MISSED, PostState.QUEUED), "a missed post waits for a person, no catch-up burst")
        assertTrue(m.canMove(PostState.MISSED, PostState.PLANNED))
        for (s in listOf(PostState.QUEUED, PostState.FILLED, PostState.SENDING, PostState.UNKNOWN, PostState.HELD, PostState.MISSED)) {
            assertTrue(m.timeLimit(s) != null, "$s has a time limit")
        }
        assertEquals(setOf(PostState.EXPIRED, PostState.SKIPPED, PostState.CANCELLED, PostState.CLOSED), m.finalStates)
    }

    private val usd = Money(499, "USD")
    private val good = ProductFacts(ProductState.ACTIVE, inStock = true, paused = false, price = usd, priceHeld = false, leftSource = false)

    @Test
    fun `fill skips sold out, cancels delisted, uses the last price while checks fail and holds a post with no real USD price`() {
        assertEquals(FillDecision.Fill(usd), FillRules.decide(good))
        assertEquals(FillDecision.Fill(usd), FillRules.decide(good.copy(state = ProductState.UNKNOWN)))
        assertEquals(FillDecision.Skip, FillRules.decide(good.copy(state = ProductState.SOLD_OUT, inStock = false)))
        assertEquals(FillDecision.Skip, FillRules.decide(good.copy(state = ProductState.UNKNOWN, inStock = false)))
        assertEquals(FillDecision.Skip, FillRules.decide(good.copy(paused = true)))
        assertEquals(FillDecision.Skip, FillRules.decide(good.copy(leftSource = true)), "fell off its feed")
        assertEquals(FillDecision.Cancel, FillRules.decide(good.copy(state = ProductState.DELISTED)))
        assertEquals(FillDecision.Cancel, FillRules.decide(good.copy(state = ProductState.ARCHIVED)))
        assertEquals(FillDecision.Hold(HoldReason.NO_PRICE), FillRules.decide(good.copy(price = null)), "even when the words show no price")
        assertEquals(
            FillDecision.Hold(HoldReason.PRICE_HELD),
            FillRules.decide(good.copy(priceHeld = true)),
            "a price jump waits for a person",
        )
        assertEquals(FillDecision.Hold(HoldReason.PRICE_NOT_USD), FillRules.decide(good.copy(price = Money(499, "EUR"))))
        assertTrue(FillRules.plannable(good.copy(state = ProductState.UNKNOWN)))
        for (bad in listOf(
            good.copy(state = ProductState.UNKNOWN, inStock = false),
            good.copy(paused = true),
            good.copy(price = null),
            good.copy(priceHeld = true),
            good.copy(leftSource = true),
        )) {
            assertFalse(FillRules.plannable(bad), "$bad")
        }
    }

    @Test
    fun `pre-flight holds for every missing condition`() {
        val ok = PreFlightFacts(
            postingStage = true,
            automatic = true,
            isMember = true,
            canSend = true,
            slowModeUntil = null,
            permissionValid = true,
            destinationPaused = false,
            accountPaused = false,
        )
        assertNull(PreFlight.check(ok, start))
        assertEquals(HoldReason.PERMISSION, PreFlight.check(ok.copy(permissionValid = false), start))
        assertEquals(HoldReason.NOT_POSTING, PreFlight.check(ok.copy(postingStage = false), start), "taken out of Posting")
        assertEquals(HoldReason.ASSISTED, PreFlight.check(ok.copy(automatic = false), start), "a person posts there")
        assertEquals(HoldReason.NOT_A_MEMBER, PreFlight.check(ok.copy(isMember = false), start))
        assertEquals(HoldReason.NO_SEND_RIGHTS, PreFlight.check(ok.copy(canSend = false), start))
        assertEquals(HoldReason.SLOW_MODE, PreFlight.check(ok.copy(slowModeUntil = start.plusSeconds(60)), start))
        assertNull(PreFlight.check(ok.copy(slowModeUntil = start.minusSeconds(1)), start))
        assertEquals(HoldReason.DESTINATION_PAUSED, PreFlight.check(ok.copy(destinationPaused = true), start))
        assertEquals(HoldReason.ACCOUNT_PAUSED, PreFlight.check(ok.copy(accountPaused = true), start))
    }

    @Test
    fun `a post whose image shows a link goes only where links are allowed`() {
        val d = listOf(
            PlanDestination(1, 1, ZoneOffset.UTC, rules(links = false), "es"),
            PlanDestination(2, 1, ZoneOffset.UTC, rules(links = true), "es"),
        )
        val post = PlanPost(10, 1, "es", ProductType.GAME_COINS, PostType.PHOTO, showsLink = true, textHash = "t")
        val slots = Planner.plan(Planner.Request(start, start.plus(Duration.ofDays(1)), d, listOf(post), emptyList()), Random(1))
        assertEquals(setOf(2L), slots.map { it.destinationId }.toSet())
        val words = post.copy(showsLink = false, usesLink = true)
        val byWords = Planner.plan(Planner.Request(start, start.plus(Duration.ofDays(1)), d, listOf(words), emptyList()), Random(1))
        assertEquals(setOf(2L), byWords.map { it.destinationId }.toSet(), "link words too")
    }

    @Test
    fun `a simulated week with 10 accounts and 500 groups breaks no cap, gap or ceiling and has no duplicate send key`() {
        val random = Random(42)
        val zones = listOf("UTC", "Asia/Dhaka", "America/Sao_Paulo", "Europe/Paris", "Asia/Manila").map { ZoneId.of(it) }
        val languages = listOf("es", "pt", "vi", "fil", "ar")
        val destinations = (1L..500L).map { id ->
            val perDay = if (id % 7 == 0L) 2 else 1
            PlanDestination(
                id = id,
                accountId = (id - 1) / 50 + 1,
                zone = zones[(id % zones.size).toInt()],
                rules = rules(
                    perDay = perDay,
                    perWeek = if (perDay ==
                        2
                    ) {
                        7
                    } else {
                        4
                    },
                    gapHours = if (perDay == 2) 6 else 24,
                    from = 9 + (id % 3).toInt(),
                ),
                language = languages[(id % languages.size).toInt()],
            )
        }
        val posts = languages.flatMapIndexed { i, l ->
            (1L..6L).map { p -> PlanPost(i * 100 + p, p, l, ProductType.GAME_COINS, PostType.PHOTO, false, "text-$l-$p") }
        }
        val booked = mutableListOf<Booked>()
        val all = mutableListOf<PlannedSlot>()
        // The scheduler plans the next day every hour; each run sees everything planned before.
        var now = start
        while (now < start.plus(Duration.ofDays(7))) {
            val slots = Planner.plan(Planner.Request(now, now.plus(Duration.ofDays(1)), destinations, posts, booked), random)
            slots.forEach { booked += Booked(it.destinationId, it.accountId, it.slot, it.productId, it.textHash) }
            all += slots
            now = now.plus(Duration.ofHours(1))
        }
        assertTrue(all.size > 1000, "it really planned (${all.size})")
        assertEquals(emptyList(), breaches(all, destinations.associateBy { it.id }))
    }

    /** An independent check of every limit, written apart from the planner. */
    private fun breaches(slots: List<PlannedSlot>, byId: Map<Long, PlanDestination>): List<String> {
        val keys = slots.map { s ->
            SendKey.of(s.readyPostId, s.destinationId, s.slot.atZone(byId.getValue(s.destinationId).zone).toLocalDate())
        }
        val duplicates = if (keys.size != keys.toSet().size) listOf("duplicate send keys") else emptyList()
        return duplicates +
            slots.groupBy { it.destinationId }.flatMap { (id, mine) -> destinationBreaches(byId.getValue(id), mine) } +
            slots.groupBy { it.accountId }.flatMap { (account, mine) -> accountBreaches(account, mine) }
    }

    private fun destinationBreaches(d: PlanDestination, mine: List<PlannedSlot>): List<String> = buildList {
        val r = d.rules
        mine.forEach { if (!r.allowsAt(it.slot, d.zone)) add("${d.id} outside its hours at ${it.slot}") }
        mine.groupBy { it.slot.atZone(d.zone).toLocalDate() }.forEach { (day, s) ->
            if (s.size >
                r.maxPostsPerDay
            ) {
                add("${d.id}: ${s.size} on $day")
            }
        }
        mine.groupBy {
            it.slot.atZone(d.zone).let { z -> z.get(IsoFields.WEEK_BASED_YEAR) * 100 + z.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) }
        }
            .forEach { (w, s) -> if (s.size > r.maxPostsPerWeek) add("${d.id}: ${s.size} in week $w") }
        mine.sortedBy { it.slot }.zipWithNext().forEach { (a, b) ->
            if (Duration.between(a.slot, b.slot) < Duration.ofHours(r.minGapHours.toLong())) add("${d.id}: gap ${a.slot} ${b.slot}")
        }
        if (r.maxPostsPerDay > Ceilings.POSTS_PER_GROUP_PER_DAY && d.id % 7 != 0L) add("${d.id} above the ceiling")
    }

    private fun accountBreaches(account: Long, mine: List<PlannedSlot>): List<String> = buildList {
        mine.groupBy { it.slot.atZone(ZoneOffset.UTC).toLocalDate() }.forEach { (day, s) ->
            val groups = s.map { it.destinationId }.toSet().size
            if (groups > Ceilings.GROUPS_PER_ACCOUNT_PER_DAY) add("account $account: $groups groups on $day")
        }
        mine.sortedBy { it.slot }.zipWithNext().forEach { (a, b) ->
            if (Duration.between(a.slot, b.slot) < Duration.ofMinutes(Ceilings.ACCOUNT_GAP_MIN_MINUTES.toLong())) {
                add("account $account: ${a.slot} and ${b.slot} too close")
            }
        }
    }

    @Test
    fun `days the rules do not allow get nothing, and a destination that allows nothing is left out`() {
        val weekdays = RulesEngine.resolve(RuleSet(days = setOf(DayOfWeek.SATURDAY)), null)
        val d = PlanDestination(1, 1, ZoneOffset.UTC, weekdays, "es")
        val post = PlanPost(1, 1, "es", ProductType.GAME_COINS, PostType.PHOTO, false, "t")
        val slots = Planner.plan(Planner.Request(start, start.plus(Duration.ofDays(7)), listOf(d), listOf(post), emptyList()), Random(3))
        assertTrue(slots.all { it.slot.atZone(ZoneOffset.UTC).dayOfWeek == DayOfWeek.SATURDAY })
        val none = d.copy(rules = weekdays.copy(maxPostsPerDay = 0))
        assertEquals(
            emptyList(),
            Planner.plan(Planner.Request(start, start.plus(Duration.ofDays(7)), listOf(none), listOf(post), emptyList()), Random(3)),
        )
    }

    @Test
    fun `the same words to more than five groups on one day are flagged`() {
        val slots = (1L..6L).map { PlannedSlot(it, 1, 1, 1, start.plusSeconds(it * 600), "same") }
        assertEquals(setOf("same"), Planner.sameTextWarnings(slots))
        assertEquals(emptySet(), Planner.sameTextWarnings(slots.take(5)))
    }

    private companion object {
        const val CLOSE_HOUR = 21
    }
}
