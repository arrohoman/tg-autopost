package autopost.core.domain

import autopost.core.domain.kit.StateMachine
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.IsoFields

/** Where one post to one destination is (PLAN.md Sprint 10). */
enum class PostState {
    PLANNED,
    QUEUED,
    FILLED,
    SENDING,
    SENT,
    FAILED,
    UNKNOWN,
    HELD,
    MISSED,
    SKIPPED,
    EXPIRED,
    CANCELLED,
    CLOSED,
}

/**
 * The post state machine on the shared kit. Every waiting state has a time limit, so nothing waits forever: a slot that
 * passed while the PC slept is Missed (a person decides, guardrail 13: no catch-up burst), a send that never answered
 * is Unknown (checked, then Sent or Held, never sent again), and Held or Missed posts nobody touched expire.
 */
object PostStates {
    val machine: StateMachine<PostState> = StateMachine.table(PostState.entries) {
        allow(PostState.PLANNED, PostState.QUEUED, because = "its slot is near")
        allow(PostState.QUEUED, PostState.FILLED, because = "price, stock, link and image were filled at send time")
        allow(PostState.FILLED, PostState.SENDING, because = "the pre-flight check passed")
        allow(PostState.FILLED, PostState.QUEUED, because = "the group's slow mode is on: it waits in full, nothing was sent")
        allow(PostState.SENDING, PostState.SENT, because = "the sender confirmed it")
        allow(PostState.SENDING, PostState.FAILED, because = "the sender reported an error")
        allow(PostState.SENDING, PostState.UNKNOWN, because = "no answer came (a crash or a time-out)")
        allow(PostState.SENDING, PostState.QUEUED, because = "Telegram asked for a wait and refused the send: nothing was sent")
        allow(PostState.UNKNOWN, PostState.SENT, because = "the check found it in the chat")
        allow(PostState.UNKNOWN, PostState.HELD, because = "the check did not find it; a person decides")
        allow(PostState.FAILED, PostState.HELD, because = "an error holds the post for a person; nothing retries blindly")
        allow(
            listOf(PostState.PLANNED, PostState.QUEUED, PostState.FILLED),
            PostState.MISSED,
            because = "the slot passed before it could go (the PC slept or was off)",
        )
        allow(listOf(PostState.PLANNED, PostState.QUEUED, PostState.FILLED), PostState.HELD, because = "a check or a person held it")
        allow(
            listOf(PostState.PLANNED, PostState.QUEUED, PostState.FILLED),
            PostState.SKIPPED,
            because = "sold out, or a person skipped it",
        )
        allow(
            listOf(PostState.PLANNED, PostState.QUEUED, PostState.FILLED, PostState.HELD, PostState.MISSED),
            PostState.CANCELLED,
            because = "delisted, no longer allowed, or a person cancelled it",
        )
        allow(listOf(PostState.HELD, PostState.MISSED), PostState.PLANNED, because = "a person planned it again")
        allow(listOf(PostState.HELD, PostState.MISSED), PostState.EXPIRED, because = "nobody decided in time")
        allow(listOf(PostState.SENT, PostState.FAILED), PostState.CLOSED, because = "the day is over, or a person closed it")
        limit(PostState.QUEUED, Duration.ofHours(2))
        limit(PostState.FILLED, Duration.ofMinutes(10))
        limit(PostState.SENDING, Duration.ofMinutes(5))
        limit(PostState.UNKNOWN, Duration.ofDays(1))
        limit(PostState.HELD, Duration.ofDays(7))
        limit(PostState.MISSED, Duration.ofDays(7))
        limit(PostState.SENT, Duration.ofDays(1))
    }

    /**
     * States that hold a send key: while a post is in one of these, no other post may take its key. Missed and Held posts
     * keep theirs: they wait for a person, so nothing plans the same words there again by itself (guardrail 13).
     */
    val KEY_HOLDING: Set<PostState> = setOf(
        PostState.PLANNED, PostState.QUEUED, PostState.FILLED, PostState.SENDING, PostState.SENT, PostState.FAILED,
        PostState.UNKNOWN, PostState.HELD, PostState.MISSED, PostState.CLOSED,
    )

    /**
     * States that count against caps and gaps: what is or will be in the chat, and what waits for a person (a Missed or
     * Held post keeps its place, so the planner never fills its day by itself: a catch-up needs a person).
     */
    val COUNTED: Set<PostState> = setOf(
        PostState.PLANNED, PostState.QUEUED, PostState.FILLED, PostState.SENDING, PostState.SENT, PostState.UNKNOWN,
        PostState.FAILED, PostState.HELD, PostState.MISSED, PostState.CLOSED,
    )
}

/** Each post has one send key: ready post + destination + slot date (guardrail 13). Its unique index stops duplicates. */
object SendKey {
    fun of(readyPostId: Long, destinationId: Long, slotDate: LocalDate): String = "$readyPostId:$destinationId:$slotDate"
}

/** What the fill step does with a post at send time, from the product as it is now. */
sealed interface FillDecision {
    /** Go ahead with this price (the last known one while checks fail). */
    data class Fill(val price: Money?) : FillDecision

    /** Out of stock: this slot is skipped. */
    data object Skip : FillDecision

    /** The product is gone (delisted or archived): the post is cancelled. */
    data object Cancel : FillDecision

    data class Hold(val reason: HoldReason) : FillDecision
}

/** Why a post is held for a person. */
enum class HoldReason {
    WORDS_CHANGED,
    NO_PRICE,
    PRICE_HELD,
    LINK_NOT_ALLOWED,
    NOT_POSTING,
    ASSISTED,
    PRICE_NOT_USD,
    LINK_NOT_SET,
    TOO_LONG,
    NO_IMAGE,
    IMAGE_SHOWS_LINK,
    NOT_A_MEMBER,
    NO_SEND_RIGHTS,
    SLOW_MODE,
    PERMISSION,
    DESTINATION_PAUSED,
    ACCOUNT_PAUSED,
    SEND_FAILED,
    MEDIA_FORBIDDEN,
    ACCOUNT_LIMITED,
    GROUP_FORBIDDEN,
    NOT_CONNECTED,

    /** The group is live but this build or install may not send for real now (setup incomplete, dry run forced). */
    LIVE_OFF,
    NOT_CONFIRMED,
    PERSON,
}

/** What the fill step and the planner know about a product right now. */
data class ProductFacts(
    val state: ProductState,
    val inStock: Boolean,
    /** A person paused its posting. */
    val paused: Boolean,
    val price: Money?,
    /** A price jump waits for a person to confirm it (Sprint 5): the confirmed price is no longer the real one. */
    val priceHeld: Boolean,
    /** It was not in its source's last good load (it fell off the feed or the page). */
    val leftSource: Boolean,
)

object FillRules {
    /**
     * Sold out, paused or gone from its source skips the slot; delisted or archived cancels it. A product with no price,
     * a held price or a price not in US dollars is held: a post always states the real price (guardrail 14), whether
     * or not its words show it. Unknown (checks failing) goes ahead with the last known price only if its last stock was
     * in stock.
     */
    fun decide(f: ProductFacts): FillDecision = when {
        f.state == ProductState.DELISTED || f.state == ProductState.ARCHIVED -> FillDecision.Cancel
        f.paused || f.leftSource || !f.inStock -> FillDecision.Skip
        f.state != ProductState.ACTIVE && f.state != ProductState.UNKNOWN -> FillDecision.Skip
        f.price == null -> FillDecision.Hold(HoldReason.NO_PRICE)
        f.priceHeld -> FillDecision.Hold(HoldReason.PRICE_HELD)
        !autopost.core.domain.kit.PriceRules.canShow(f.price) -> FillDecision.Hold(HoldReason.PRICE_NOT_USD)
        else -> FillDecision.Fill(f.price)
    }

    /**
     * May the planner use a product? Only one that [decide] would send as it is now: Active, or Unknown with its last
     * stock in stock, with a confirmed price in US dollars, not paused and still in its source (Sprint 5's conditions).
     */
    fun plannable(f: ProductFacts): Boolean = decide(f) is FillDecision.Fill
}

/** What the pre-flight check knows just before a send. Sender-specific facts come from the sender (Sprint 11). */
data class PreFlightFacts(
    /** The destination is at the Posting stage (an admin's yes on record and nobody took it out since; guardrail 1). */
    val postingStage: Boolean,
    /** Its rules say the app posts (Automatic), not a person (Assisted). */
    val automatic: Boolean,
    val isMember: Boolean,
    val canSend: Boolean,
    val slowModeUntil: Instant?,
    val permissionValid: Boolean,
    val destinationPaused: Boolean,
    val accountPaused: Boolean,
)

object PreFlight {
    fun check(f: PreFlightFacts, now: Instant): HoldReason? = when {
        !f.permissionValid -> HoldReason.PERMISSION
        !f.postingStage -> HoldReason.NOT_POSTING
        !f.automatic -> HoldReason.ASSISTED
        f.destinationPaused -> HoldReason.DESTINATION_PAUSED
        f.accountPaused -> HoldReason.ACCOUNT_PAUSED
        !f.isMember -> HoldReason.NOT_A_MEMBER
        !f.canSend -> HoldReason.NO_SEND_RIGHTS
        f.slowModeUntil != null && f.slowModeUntil > now -> HoldReason.SLOW_MODE
        else -> null
    }
}

/** A destination the planner may fill, with its decided rules. Only destinations that may be posted to are given. */
data class PlanDestination(val id: Long, val accountId: Long, val zone: ZoneId, val rules: EffectiveRules, val language: String)

/** An approved ready post the planner may use. */
data class PlanPost(
    val readyPostId: Long,
    val productId: Long,
    val language: String,
    val productType: ProductType,
    val postType: PostType,
    /** The image shows a link or an @name: it goes only where links are allowed. */
    val showsLink: Boolean,
    /** The same words, for the "more than 5 groups" warning. */
    val textHash: String,
    /** The words use {link} or {support}, or show a link or an @name: they go only where links are allowed. */
    val usesLink: Boolean = false,
)

/** A post that is or will be in a chat, for caps and gaps. */
data class Booked(val destinationId: Long, val accountId: Long, val slot: Instant, val productId: Long, val textHash: String = "")

data class PlannedSlot(
    val destinationId: Long,
    val accountId: Long,
    val readyPostId: Long,
    val productId: Long,
    val slot: Instant,
    val textHash: String,
)

/**
 * The planner (PLAN.md Sprint 10). It only ever places a post where every limit still holds, judged with the
 * destination's own rules (the Sprint 4 rules engine's decided values) and the ceilings: posts a day and a week per
 * destination (in its own time zone), the gap between its posts, its hours and days, at most
 * [Ceilings.GROUPS_PER_ACCOUNT_PER_DAY] groups per account per day, and a random gap of
 * [Ceilings.ACCOUNT_GAP_MIN_MINUTES] to [Ceilings.ACCOUNT_GAP_MAX_MINUTES] minutes between an account's posts.
 */
@Suppress("TooManyFunctions") // One function per limit, so each is read and tested on its own.
object Planner {
    /** A slot is never closer than this to now, so it can be queued, filled and checked first. */
    val LEAD: Duration = Duration.ofMinutes(5)

    /** Everything one planner run looks at. [booked] is what is or will be in a chat already. */
    data class Request(
        val now: Instant,
        val until: Instant,
        val destinations: List<PlanDestination>,
        val posts: List<PlanPost>,
        val booked: List<Booked>,
    )

    fun plan(request: Request, random: java.util.Random): List<PlannedSlot> {
        val schedule = request.booked.toMutableList()
        val planned = mutableListOf<PlannedSlot>()
        val usable = request.destinations.sortedBy { it.id }.filterNot { it.rules.allowsNothing() }
            .map { d -> d to request.posts.filter { fits(it, d) } }
            .filter { (_, fits) -> fits.isNotEmpty() }
        for ((d, fits) in usable) {
            var slot = nextSlot(d, schedule, request.now, request.until, random)
            while (slot != null) {
                val pick = fits.minWith(compareBy({ lastUse(it.productId, d.id, schedule) }, { it.productId }))
                schedule += Booked(d.id, d.accountId, slot, pick.productId, pick.textHash)
                planned += PlannedSlot(d.id, d.accountId, pick.readyPostId, pick.productId, slot, pick.textHash)
                slot = nextSlot(d, schedule, request.now, request.until, random)
            }
        }
        return planned.sortedBy { it.slot }
    }

    /** Words going to more than [Ceilings.SAME_TEXT_WARNING_GROUPS] groups on one day: worth a warning (guardrail 2). */
    fun sameTextWarnings(slots: List<PlannedSlot>): Set<String> = slots
        .groupBy { it.textHash to it.slot.atZone(ZoneOffset.UTC).toLocalDate() }
        .filterValues { s -> s.map { it.destinationId }.toSet().size > Ceilings.SAME_TEXT_WARNING_GROUPS }
        .keys.map { it.first }.toSet()

    /**
     * Whether a person may put a post at [t] in [d]: the same limits the planner keeps, against everything already booked
     * (the post being moved left out by the caller). A person can move a post, never past a limit (guardrail 2).
     */
    fun allows(d: PlanDestination, schedule: List<Booked>, t: Instant): Boolean = !d.rules.allowsNothing() &&
        d.rules.allowsAt(t, d.zone) &&
        pushPast(d, schedule.filter { it.destinationId == d.id }, schedule, t, java.util.Random(0)) == null

    /** The first slot after [after] that breaks no limit, or null within [until]. */
    fun nextFreeSlot(d: PlanDestination, schedule: List<Booked>, after: Instant, until: Instant, random: java.util.Random): Instant? =
        if (d.rules.allowsNothing()) null else nextSlot(d, schedule, after.minus(LEAD), until, random)

    private fun fits(p: PlanPost, d: PlanDestination): Boolean = p.language == d.language &&
        p.productType in d.rules.productTypes &&
        p.postType in d.rules.postTypes &&
        (d.rules.languages == null || p.language in d.rules.languages) &&
        (!(p.showsLink || p.usesLink) || d.rules.linksAllowed)

    private fun lastUse(productId: Long, destinationId: Long, schedule: List<Booked>): Instant =
        schedule.filter { it.destinationId == destinationId && it.productId == productId }.maxOfOrNull { it.slot } ?: Instant.EPOCH

    /** The first moment at or after now + [LEAD] that breaks no limit, or null if there is none before [until]. */
    private fun nextSlot(d: PlanDestination, schedule: List<Booked>, now: Instant, until: Instant, random: java.util.Random): Instant? {
        val mine = schedule.filter { it.destinationId == d.id }
        var t = now.plus(LEAD)
        repeat(MAX_STEPS) {
            t = d.rules.nextAllowedAt(t, d.zone) ?: return null
            if (t > until) return null
            val pushed = pushPast(d, mine, schedule, t, random)
            if (pushed == null) return t
            t = pushed
        }
        return null
    }

    /** Null when [t] breaks nothing; otherwise the earliest later time worth trying. */
    private fun pushPast(d: PlanDestination, mine: List<Booked>, schedule: List<Booked>, t: Instant, random: java.util.Random): Instant? =
        destinationLimit(d, mine, t) ?: accountLimit(d, schedule.filter { it.accountId == d.accountId }, t, random)

    /** The destination's own limits: posts a day and a week (in its zone), and the gap between its posts. */
    private fun destinationLimit(d: PlanDestination, mine: List<Booked>, t: Instant): Instant? {
        val day = t.atZone(d.zone).toLocalDate()
        val gap = Duration.ofHours(d.rules.minGapHours.toLong())
        return when {
            mine.count {
                it.slot.atZone(d.zone).toLocalDate() == day
            } >= d.rules.maxPostsPerDay -> day.plusDays(1).atStartOfDay(d.zone).toInstant()
            mine.count { sameWeek(it.slot, t, d.zone) } >= d.rules.maxPostsPerWeek -> nextWeek(t, d.zone)
            else -> mine.firstOrNull { Duration.between(it.slot, t).abs() < gap }?.slot?.plus(gap)
        }
    }

    /** The account's ceilings: groups a day (UTC) and a random 3 to 10 minute gap between its posts. */
    private fun accountLimit(d: PlanDestination, account: List<Booked>, t: Instant, random: java.util.Random): Instant? {
        val utcDay = t.atZone(ZoneOffset.UTC).toLocalDate()
        val groupsToday = account.filter { it.slot.atZone(ZoneOffset.UTC).toLocalDate() == utcDay }.map { it.destinationId }.toSet()
        if (d.id !in groupsToday && groupsToday.size >= Ceilings.GROUPS_PER_ACCOUNT_PER_DAY) {
            return utcDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
        }
        val minGap = Duration.ofMinutes(Ceilings.ACCOUNT_GAP_MIN_MINUTES.toLong())
        return account.firstOrNull { Duration.between(it.slot, t).abs() < minGap }?.let {
            val extra = random.nextInt(Ceilings.ACCOUNT_GAP_MAX_MINUTES - Ceilings.ACCOUNT_GAP_MIN_MINUTES + 1).toLong()
            it.slot.plus(minGap).plus(Duration.ofMinutes(extra))
        }
    }

    private fun sameWeek(a: Instant, b: Instant, zone: ZoneId): Boolean {
        val x = a.atZone(zone)
        val y = b.atZone(zone)
        return x.get(IsoFields.WEEK_BASED_YEAR) == y.get(IsoFields.WEEK_BASED_YEAR) &&
            x.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) == y.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
    }

    /** Monday 00:00 of the next ISO week, in the destination's zone. */
    private fun nextWeek(t: Instant, zone: ZoneId): Instant = t.atZone(
        zone,
    ).toLocalDate().with(java.time.temporal.TemporalAdjusters.next(java.time.DayOfWeek.MONDAY)).atStartOfDay(zone).toInstant()

    private const val MAX_STEPS = 500
}
