package autopost.scheduler

import autopost.core.data.AccountHealthRepository
import autopost.core.data.CatalogProduct
import autopost.core.data.DestinationRepository
import autopost.core.data.DestinationView
import autopost.core.data.ImageRepository
import autopost.core.data.NewPost
import autopost.core.data.Post
import autopost.core.data.PostRepository
import autopost.core.data.PostTextRepository
import autopost.core.data.ProductRepository
import autopost.core.data.ReadyPostRepository
import autopost.core.data.ScheduleEvent
import autopost.core.data.ScheduleKind
import autopost.core.domain.Action
import autopost.core.domain.AppSettings
import autopost.core.domain.Booked
import autopost.core.domain.Ceilings
import autopost.core.domain.CommunityStage
import autopost.core.domain.EffectiveRules
import autopost.core.domain.FillRules
import autopost.core.domain.HoldReason
import autopost.core.domain.Outcome
import autopost.core.domain.PauseReason
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.PermissionState
import autopost.core.domain.Person
import autopost.core.domain.PlanDestination
import autopost.core.domain.PlanPost
import autopost.core.domain.PlannedSlot
import autopost.core.domain.Planner
import autopost.core.domain.PostState
import autopost.core.domain.PostStates
import autopost.core.domain.PostType
import autopost.core.domain.PostingMode
import autopost.core.domain.PreFlight
import autopost.core.domain.PreFlightFacts
import autopost.core.domain.PreviewRules
import autopost.core.domain.ReadyPostState
import autopost.core.domain.SendAction
import autopost.core.domain.SendKey
import autopost.core.domain.TeamPermissions
import autopost.pipeline.ImageService
import autopost.pipeline.TemplateWords
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Random

/** The stores the scheduler reads and changes. */
class SchedulerStores(
    val posts: PostRepository,
    val readyPosts: ReadyPostRepository,
    val texts: PostTextRepository,
    val products: ProductRepository,
    val places: SchedulerPlaces,
    val images: ImageRepository,
) {
    val destinations: DestinationRepository get() = places.destinations
    val health: AccountHealthRepository get() = places.health

    fun destination(id: Long): DestinationView? = destinations.byId(id)
}

/** Where posts go: the destinations, and the accounts' health (a paused account sends nothing). */
class SchedulerPlaces(val destinations: DestinationRepository, val health: AccountHealthRepository)

/**
 * [mayGoLive]: whether this account may really send (a release build not forced into dry run, or a dev build on
 * Telegram's test environment); a post goes live only if this and its destination's live switch both say so.
 * [sessionReady]: whether the account's Telegram session is connected now; a live post whose session is not ready is held
 * for a person (NOT_CONNECTED), never quietly sent as a dry run instead.
 */
class LiveAccess(val mayGoLive: (accountId: Long) -> Boolean = { false }, val sessionReady: (accountId: Long) -> Boolean = { true })

/** Randomness for gaps, and how often the planner runs: its horizon is a day, so every few hours or less plans all in time. */
class Pace(val random: Random = Random(), val planEvery: Duration = Scheduler.PLAN_EVERY)

/** The scheduler's settings and seams: the owner's settings, Telegram's caption limit, randomness and the log. */
class SchedulerSetup(
    val settings: () -> AppSettings,
    /** Telegram's caption limit (from TDLib when connected). */
    val captionLimit: () -> Int = { PreviewRules.TELEGRAM_CAPTION_LIMIT },
    /** Randomness for gaps, and how often the planner runs. */
    val pace: Pace = Pace(),
    val log: (String) -> Unit = {},
    /** Whether each account may really send, and whether its session is connected (Sprint 11, guardrail 12). */
    val live: LiveAccess = LiveAccess(),
    /** Tells the owner something needs them now (the approval bot and the log). */
    val alert: (String) -> Unit = {},
)

/** Why a person's schedule change did nothing. */
enum class ScheduleRefusal { NOT_ALLOWED, NOT_FOUND, WRONG_STATE, BREAKS_A_LIMIT, NO_FREE_SLOT }

/** What one tick did, for the log and tests. */
data class TickReport(val planned: Int, val sent: Int, val held: Int, val missed: Int)

/**
 * The scheduler (PLAN.md Sprint 10). Each tick (once a minute): posts whose slot passed while the PC slept become Missed
 * and wait for a person (no catch-up burst, guardrail 13); sends left unanswered by a crash are checked, never resent;
 * the planner fills the next day within every limit; near posts are queued; due posts are filled with the price, stock,
 * link and image as they are now, checked once more and handed to the sender. One post per account per tick.
 */
@Suppress("TooManyFunctions") // One function per step of a tick and per press on the calendar.
class Scheduler(
    private val stores: SchedulerStores,
    private val sender: Sender,
    images: ImageService?,
    setup: SchedulerSetup,
    private val clock: Clock,
) {
    private val posts = stores.posts
    private val random = setup.pace.random
    private val planEvery = setup.pace.planEvery
    private val log = setup.log
    private val mayGoLive = setup.live.mayGoLive
    private val sessionReady = setup.live.sessionReady
    private val alert = setup.alert
    private val filler = Filler(stores, images, setup.settings, setup.captionLimit)

    /** One lock for every change to the schedule: the planner's runs and every person's move, push or re-plan. */
    private val scheduleLock = Any()

    @Volatile private var lastPlan: Instant = Instant.EPOCH

    suspend fun tick(): TickReport {
        val now = clock.instant()
        val missed = markMissed(now)
        expire(now)
        checkUnanswered(now)
        // Planning reads every destination and ready post: every quarter hour is enough (the horizon is a day).
        val planned = if (Duration.between(lastPlan, now) >= planEvery) plan(now).also { lastPlan = now } else 0
        queueNear(now)
        val (sent, held) = sendDue(now)
        return TickReport(planned, sent, held, missed)
    }

    /** True while a post is queued or due within the next half hour: the app keeps the PC awake. */
    fun needsAwake(now: Instant = clock.instant()): Boolean =
        posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED, PostState.FILLED, PostState.SENDING))
            .any { it.slot <= now.plus(AWAKE_AHEAD) }

    // ---- steps of a tick

    /** A slot that passed by more than [GRACE] before it went is Missed: it waits for a person, never goes late. */
    private fun markMissed(now: Instant): Int {
        val late = posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED, PostState.FILLED)).filter { it.slot < now.minus(GRACE) }
        late.forEach { posts.move(it.id, PostState.MISSED, "the slot passed while the app could not send", ACTOR) }
        if (late.isNotEmpty()) log("${late.size} posts missed their slot; they wait for a person")
        return late.size
    }

    /** Held and Missed posts nobody decided in time expire; sent posts close after a day. */
    private fun expire(now: Instant) {
        for (state in listOf(PostState.HELD, PostState.MISSED, PostState.SENT)) {
            val limit = PostStates.machine.timeLimit(state) ?: continue
            val to = if (state == PostState.SENT) PostState.CLOSED else PostState.EXPIRED
            posts.inStates(listOf(state)).filter { it.stateAt.plus(limit) <= now }.forEach { posts.move(it.id, to, "time limit", ACTOR) }
        }
    }

    /** A send with no answer (a crash, a time-out) is checked in the chat, then Sent or Held: never sent again. */
    private suspend fun checkUnanswered(now: Instant) {
        val sendingLimit = checkNotNull(PostStates.machine.timeLimit(PostState.SENDING))
        posts.inStates(listOf(PostState.SENDING)).filter { it.stateAt.plus(sendingLimit) <= now }
            .forEach { posts.move(it.id, PostState.UNKNOWN, "no answer from the sender", ACTOR) }
        val unknownLimit = checkNotNull(PostStates.machine.timeLimit(PostState.UNKNOWN))
        for (p in posts.inStates(listOf(PostState.UNKNOWN))) {
            val destination = stores.destination(p.destinationId)
            val found = destination?.let { sender.confirm(p, it) }
            when {
                found == true -> posts.move(p.id, PostState.SENT, "found in the chat", ACTOR)
                found == false || p.stateAt.plus(unknownLimit) <= now -> {
                    posts.move(p.id, PostState.HELD, HoldReason.NOT_CONFIRMED.name, ACTOR)
                    alert(AlertTexts.notConfirmed(destination?.title ?: "a group"))
                }
            }
        }
    }

    /** Plans the next day with what may be posted, within every limit. Returns how many posts were planned. */
    private fun plan(now: Instant): Int = synchronized(scheduleLock) { planLocked(now) }

    /**
     * Under [scheduleLock]: the bookings the planner reads and the posts it saves are never mixed with a person's move
     * in between, so the two together can never break a cap or a gap (guardrail 2).
     */
    private fun planLocked(now: Instant): Int {
        val slots = planSlots(now)
        val destinations = slots.map { it.destinationId }.toSet().associateWith { stores.destination(it) }
        val saved = posts.plan(
            slots.mapNotNull { s ->
                val d = destinations[s.destinationId] ?: return@mapNotNull null
                NewPost(
                    s.readyPostId, s.destinationId, s.accountId, s.productId, d.languageOf(), s.slot,
                    s.slot.atZone(
                        d.timeZone,
                    ).toLocalDate(),
                    SendKey.of(s.readyPostId, s.destinationId, s.slot.atZone(d.timeZone).toLocalDate()), dryRun = d.dryRun,
                )
            },
            ACTOR,
        )
        Planner.sameTextWarnings(slots).takeIf { it.isNotEmpty() }?.let { log("The same words go to more than 5 groups on one day") }
        return saved.size
    }

    /** What the planner would add now, without saving anything: the test-run timeline uses this too. */
    fun planSlots(now: Instant = clock.instant(), horizon: Duration = HORIZON): List<PlannedSlot> {
        val destinations = planDestinations()
        if (destinations.isEmpty()) return emptyList()
        val posts = planPosts(destinations.map { it.language }.toSet())
        return Planner.plan(Planner.Request(now, now.plus(horizon), destinations, posts, booked(now)), random)
    }

    private fun planDestinations(): List<PlanDestination> {
        // Each account's pause is read once per run, not once per group.
        val accountPaused = HashMap<Long, Boolean>()
        return stores.destinations.list().mapNotNull { d ->
            val language = languageOf(d.id) ?: return@mapNotNull null
            val rules = stores.destinations.rules(d.id)?.effective ?: return@mapNotNull null
            val paused = accountPaused.getOrPut(d.accountId) { stores.health.isPaused(d.accountId) }
            PlanDestination(d.id, d.accountId, d.timeZone, rules, language).takeIf { !paused && mayPostTo(d, rules) }
        }
    }

    /**
     * At the Posting stage with a valid permission record (guardrail 1), the app posts there (Automatic, not Assisted),
     * not paused and still a member. The account's own pause (guardrail 3) is checked by the caller.
     */
    private fun mayPostTo(d: DestinationView, rules: EffectiveRules): Boolean = d.stage == CommunityStage.POSTING &&
        d.permission is PermissionState.Valid &&
        rules.postingMode == PostingMode.AUTOMATIC &&
        d.pause == null &&
        d.isMember

    private fun planPosts(languages: Set<String>): List<PlanPost> {
        // Many posts share a product (one per language): each product and its price facts are read once per run.
        val plannable = HashMap<Long, CatalogProduct?>()
        return stores.readyPosts.live().filter { it.state == ReadyPostState.APPROVED && it.language in languages }.mapNotNull { r ->
            val product = plannable.getOrPut(r.productId) {
                stores.products.product(r.productId)?.takeIf { FillRules.plannable(Filler.facts(stores.products, it)) }
            } ?: return@mapNotNull null
            val words = stores.texts.byId(r.postTextId)?.text.orEmpty()
            val layout = r.template?.let { stores.images.template(it.id, it.version) }?.layout
            if (layout != null && !TemplateWords.hasLanguage(layout, r.language)) return@mapNotNull null
            val showsLink = layout != null && TemplateWords.showsLink(layout, r.language, Filler.imageValues(product)) != false
            PlanPost(
                readyPostId = r.id,
                productId = r.productId,
                language = r.language,
                productType = product.productType,
                postType = if (r.template != null) PostType.PHOTO else PostType.TEXT,
                showsLink = showsLink,
                usesLink = Filler.usesLink(words),
                textHash = r.contentHash,
            )
        }
    }

    /** Everything that is or will be in a chat from a week back, for caps and gaps. */
    private fun booked(now: Instant): List<Booked> =
        posts.between(now.minus(Duration.ofDays(BOOKED_DAYS)), now.plus(Duration.ofDays(BOOKED_DAYS)))
            .filter { it.state in PostStates.COUNTED }
            .map { Booked(it.destinationId, it.accountId, it.slot, it.productId) }

    private fun queueNear(now: Instant) {
        posts.inStates(listOf(PostState.PLANNED)).filter { it.slot <= now.plus(QUEUE_AHEAD) }
            .forEach { posts.move(it.id, PostState.QUEUED, null, ACTOR) }
    }

    /** Due posts, one per account per tick, oldest slot first. Returns (sent, held). */
    private suspend fun sendDue(now: Instant): Pair<Int, Int> {
        var sent = 0
        var held = 0
        // The account's gap holds at send time too: a post whose account sent less than the minimum gap ago waits a tick.
        // If it waits past its grace it is Missed, never sent in a burst (guardrails 2 and 13).
        val minGap = Duration.ofMinutes(Ceilings.ACCOUNT_GAP_MIN_MINUTES.toLong())
        // A wait Telegram asked for (a flood wait on the account, slow mode in a group) is obeyed in full (guardrail 3).
        val due = posts.inStates(listOf(PostState.QUEUED))
            .filter { it.slot <= now && !waiting(posts.destinationWaitUntil(it.destinationId), now) }
            .groupBy { it.accountId }
            .filter { (account, _) -> posts.lastSendAt(account)?.let { Duration.between(it, now) >= minGap } ?: true }
            .filter { (account, _) -> !waiting(posts.accountWaitUntil(account), now) }
            .map { it.value.first() }
        for (p in due) {
            when (process(p, now)) {
                PostState.SENT -> sent++
                PostState.HELD -> held++
                else -> Unit
            }
        }
        return sent to held
    }

    private fun waiting(until: Instant?, now: Instant) = until != null && until > now

    /**
     * Fill, check and send one post. Returns where it ended. Whether it goes live is decided here, once, from the
     * destination's live switch as it is now and this build's live policy; it is written on the post before any send.
     */
    private suspend fun process(p: Post, now: Instant): PostState? {
        val (destination, filled) = when (val r = prepare(p)) {
            is Prepared.Go -> r.destination to r.filled
            is Prepared.Stop -> return end(p, r.end.state, r.end.reason)
        }
        // A live group's post is never quietly sent as a dry run instead: it is held, and the owner is told why.
        if (!destination.dryRun && !mayGoLive(p.accountId)) {
            alert(AlertTexts.liveOff(destination.title))
            return end(p, PostState.HELD, HoldReason.LIVE_OFF.name)
        }
        if (!destination.dryRun && !sessionReady(p.accountId)) {
            alert(AlertTexts.notConnected(destination.title))
            return end(p, PostState.HELD, HoldReason.NOT_CONNECTED.name)
        }
        return fillAndSend(p, destination, filled, now)
    }

    private suspend fun fillAndSend(p: Post, destination: DestinationView, filled: Filled.Ready, now: Instant): PostState? {
        val ready = markFilled(p, destination, filled) ?: return null
        return when (val check = preFlight(ready, destination, filled, now)) {
            null -> send(ready, destination, filled)
            is Check.SlowMode -> {
                // Slow mode is a wait, as SLOWMODE_WAIT_X is: the group waits in full and the post goes back to the queue.
                posts.waitDestination(p.destinationId, check.until, ACTOR)
                end(p, PostState.QUEUED, "slow mode: this group waits until ${check.until}")
            }
            is Check.Hold -> end(p, PostState.HELD, check.reason.name)
        }
    }

    /** Filled, with the exact words and image, and whether it goes live; the post as it is now, or null if it moved on. */
    private fun markFilled(p: Post, destination: DestinationView, filled: Filled.Ready): Post? {
        posts.move(p.id, PostState.FILLED, null, ACTOR) ?: return null
        posts.fill(p.id, filled.text, filled.image?.toString(), dryRun = destination.dryRun)
        return posts.byId(p.id)
    }

    private sealed interface Prepared {
        data class Go(val destination: DestinationView, val filled: Filled.Ready) : Prepared

        data class Stop(val end: Filled.End) : Prepared
    }

    /** The post's destination and approved ready post, filled; or where it ends. */
    private suspend fun prepare(p: Post): Prepared {
        val destination = stores.destination(p.destinationId)
        val ready = stores.readyPosts.byId(p.readyPostId)
        val stop = when {
            destination == null -> "the destination is gone"
            ready == null || ready.state != ReadyPostState.APPROVED -> "its words were replaced or rejected"
            else -> null
        }
        if (stop != null || destination == null || ready == null) return Prepared.Stop(Filled.End(PostState.CANCELLED, stop.orEmpty()))
        return when (val f = filler.fill(p, ready, destination)) {
            is Filled.Ready -> Prepared.Go(destination, f)
            is Filled.End -> Prepared.Stop(f)
        }
    }

    private sealed interface Check {
        data class Hold(val reason: HoldReason) : Check

        data class SlowMode(val until: Instant) : Check
    }

    private suspend fun preFlight(p: Post, destination: DestinationView, filled: Filled.Ready, now: Instant): Check? {
        val chat = sender.chatFacts(p, destination) ?: return Check.Hold(HoldReason.NOT_CONNECTED)
        if (filled.image != null && !chat.canSendPhotos) return Check.Hold(HoldReason.MEDIA_FORBIDDEN)
        val rules = stores.destinations.rules(destination.id)?.effective
        val facts = PreFlightFacts(
            postingStage = destination.stage == CommunityStage.POSTING,
            automatic = rules?.postingMode == PostingMode.AUTOMATIC,
            isMember = chat.isMember,
            canSend = chat.canSend,
            slowModeUntil = chat.slowModeUntil,
            permissionValid = destination.permission is PermissionState.Valid,
            destinationPaused = destination.pause != null,
            accountPaused = stores.health.card(p.accountId).pause != null,
        )
        return when (val reason = PreFlight.check(facts, now)) {
            null -> null
            HoldReason.SLOW_MODE -> Check.SlowMode(checkNotNull(chat.slowModeUntil))
            else -> Check.Hold(reason)
        }
    }

    private suspend fun send(p: Post, destination: DestinationView, filled: Filled.Ready): PostState? {
        val sending = posts.move(p.id, PostState.SENDING, null, ACTOR) ?: return null
        val typing = stores.destinations.rules(destination.id)?.effective?.typingStatus == true
        return when (val r = sender.send(sending, destination, filled.text, filled.image, typing)) {
            SendOutcome.Sent -> end(p, PostState.SENT, null)
            // Nothing is known: the post is checked in the chat on the next tick, then Sent or Held, never sent again.
            SendOutcome.NoAnswer -> end(p, PostState.UNKNOWN, "no answer from Telegram")
            is SendOutcome.Refused -> refused(p, destination, r)
        }
    }

    /** The error table's action for a refused send (guardrail 3). */
    private fun refused(p: Post, destination: DestinationView, r: SendOutcome.Refused): PostState? {
        val now = clock.instant()
        return when (val a = r.action) {
            is SendAction.WaitAccount -> {
                posts.waitAccount(p.accountId, now.plusSeconds(a.seconds), ACTOR)
                end(p, PostState.QUEUED, "flood wait: the account waits ${a.seconds} seconds")
            }
            is SendAction.WaitPost -> {
                posts.waitDestination(p.destinationId, now.plusSeconds(a.seconds), ACTOR)
                end(p, PostState.QUEUED, "slow mode: this group waits ${a.seconds} seconds")
            }
            SendAction.PauseAccount -> {
                stores.health.pause(p.accountId, PauseReason.WARNING, ACTOR)
                alert(AlertTexts.accountLimited(p.accountId, r.detail))
                failed(p, r.detail, HoldReason.ACCOUNT_LIMITED)
            }
            SendAction.PauseDestination -> {
                stores.destinations.pause(p.destinationId, ACTOR)
                alert(AlertTexts.groupForbidden(destination.title, r.detail))
                failed(p, r.detail, HoldReason.GROUP_FORBIDDEN)
            }
            SendAction.HoldMediaForbidden -> {
                alert(AlertTexts.mediaForbidden(destination.title))
                failed(p, r.detail, HoldReason.MEDIA_FORBIDDEN)
            }
            SendAction.RetryNetwork, SendAction.HoldAndAlert -> {
                alert(AlertTexts.sendFailed(destination.title, r.detail))
                failed(p, r.detail, HoldReason.SEND_FAILED)
            }
        }
    }

    /** Failed, then held for a person, in one transaction, so a crash never leaves a post Failed with nobody to see it. */
    private fun failed(p: Post, detail: String, reason: HoldReason): PostState? = posts.atomically {
        posts.move(p.id, PostState.FAILED, detail, ACTOR)
        end(p, PostState.HELD, reason.name)
    }

    private fun end(p: Post, state: PostState, reason: String?): PostState? = posts.move(p.id, state, reason, ACTOR)?.state

    // ---- the calendar: what a person sees and changes

    /** Posts with slots in [from, until), for the calendar. */
    fun calendar(from: Instant, until: Instant): List<Post> = posts.between(from, until)

    /** Missed and held posts, which wait for a person. */
    fun waitingForPerson(): List<Post> = posts.inStates(listOf(PostState.MISSED, PostState.HELD))

    /** Moves a post to [to]: never past a limit. The old post is cancelled and a new one planned (a slot is never edited). */
    fun move(postId: Long, to: Instant, person: Person, overrides: PermissionOverrides): Outcome<Post, ScheduleRefusal> =
        replan(postId, person, overrides, ScheduleKind.MOVED) { d, schedule ->
            // Never to a time already passed or too soon to check, and never past what the planner itself would plan.
            val now = clock.instant()
            val inWindow = !to.isBefore(now.plus(Planner.LEAD)) && !to.isAfter(now.plus(HORIZON).plus(HORIZON))
            to.takeIf { inWindow && Planner.allows(d, schedule, it) }
        }

    /** Pushes a post to the next slot after its own that breaks no limit. */
    fun push(postId: Long, person: Person, overrides: PermissionOverrides): Outcome<Post, ScheduleRefusal> =
        replan(postId, person, overrides, ScheduleKind.PUSHED) { d, schedule ->
            val old = posts.byId(postId)?.slot ?: return@replan null
            Planner.nextFreeSlot(
                d,
                schedule,
                maxOf(old.plusSeconds(1), clock.instant().plus(Planner.LEAD)),
                clock.instant().plus(HORIZON).plus(HORIZON),
                random,
            )
        }

    /** A Missed or Held post planned again at the next free slot. */
    fun replanNext(postId: Long, person: Person, overrides: PermissionOverrides): Outcome<Post, ScheduleRefusal> =
        replan(postId, person, overrides, ScheduleKind.REPLANNED) { d, schedule ->
            Planner.nextFreeSlot(d, schedule, clock.instant().plus(Planner.LEAD), clock.instant().plus(HORIZON).plus(HORIZON), random)
        }

    fun skip(postId: Long, person: Person, overrides: PermissionOverrides) =
        change(postId, person, overrides, PostState.SKIPPED, ScheduleKind.SKIPPED)

    fun hold(postId: Long, person: Person, overrides: PermissionOverrides) =
        change(postId, person, overrides, PostState.HELD, ScheduleKind.HELD)

    fun cancel(postId: Long, person: Person, overrides: PermissionOverrides) =
        change(postId, person, overrides, PostState.CANCELLED, ScheduleKind.CANCELLED)

    /** Drops a product from the schedule: its upcoming posts are cancelled and its posting paused until a person resumes it. */
    fun dropProduct(productId: Long, person: Person, overrides: PermissionOverrides): Outcome<Int, ScheduleRefusal> {
        if (!TeamPermissions.allows(person, Action.SCHEDULE, overrides)) return Outcome.Err(ScheduleRefusal.NOT_ALLOWED)
        val product = stores.products.product(productId) ?: return Outcome.Err(ScheduleRefusal.NOT_FOUND)
        if (!person.scope.coversProduct(product.productType)) return Outcome.Err(ScheduleRefusal.NOT_ALLOWED)
        return Outcome.Ok(
            posts.atomically {
                stores.products.pausePosting(productId, person.id)
                val open = posts.inStates(listOf(PostState.PLANNED, PostState.QUEUED, PostState.HELD, PostState.MISSED)).filter {
                    it.productId ==
                        productId
                }
                open.forEach { posts.move(it.id, PostState.CANCELLED, "product dropped", person.id) }
                posts.addEvent(ScheduleEvent(clock.instant(), person.id, ScheduleKind.DROPPED, null, productId, null, null, null, ""))
                open.size
            },
        )
    }

    private fun change(
        postId: Long,
        person: Person,
        overrides: PermissionOverrides,
        to: PostState,
        kind: ScheduleKind,
    ): Outcome<Post, ScheduleRefusal> {
        val p = posts.byId(postId) ?: return Outcome.Err(ScheduleRefusal.NOT_FOUND)
        allowed(person, overrides, p)?.let { return Outcome.Err(it) }
        return posts.atomically {
            val moved = posts.move(postId, to, if (to == PostState.HELD) HoldReason.PERSON.name else null, person.id)
                ?: return@atomically Outcome.Err(ScheduleRefusal.WRONG_STATE)
            posts.addEvent(ScheduleEvent(clock.instant(), person.id, kind, p.id, p.productId, p.destinationId, p.slot, null, ""))
            Outcome.Ok(moved)
        }
    }

    private fun replan(
        postId: Long,
        person: Person,
        overrides: PermissionOverrides,
        kind: ScheduleKind,
        pick: (PlanDestination, List<Booked>) -> Instant?,
    ): Outcome<Post, ScheduleRefusal> = synchronized(scheduleLock) { replanLocked(postId, person, overrides, kind, pick) }

    private fun replanLocked(
        postId: Long,
        person: Person,
        overrides: PermissionOverrides,
        kind: ScheduleKind,
        pick: (PlanDestination, List<Booked>) -> Instant?,
    ): Outcome<Post, ScheduleRefusal> {
        val (p, to, destination) = when (val t = target(postId, person, overrides, kind, pick)) {
            is Outcome.Ok -> t.value
            is Outcome.Err -> return t
        }
        val date = to.atZone(destination.timeZone).toLocalDate()
        val fresh =
            NewPost(
                p.readyPostId, p.destinationId, p.accountId, p.productId, p.language, to, date,
                SendKey.of(
                    p.readyPostId,
                    p.destinationId,
                    date,
                ),
                p.dryRun,
            )
        return try {
            posts.atomically { cancelAndPlan(p, fresh, to, kind, person) }
        } catch (_: SlotTaken) {
            Outcome.Err(ScheduleRefusal.BREAKS_A_LIMIT)
        }
    }

    private fun cancelAndPlan(p: Post, fresh: NewPost, to: Instant, kind: ScheduleKind, person: Person): Outcome<Post, ScheduleRefusal> =
        if (posts.move(p.id, PostState.CANCELLED, kind.name.lowercase(), person.id) == null) {
            Outcome.Err(ScheduleRefusal.WRONG_STATE)
        } else {
            posts.plan(listOf(fresh), person.id).singleOrNull()?.let { saved ->
                posts.addEvent(ScheduleEvent(clock.instant(), person.id, kind, p.id, p.productId, p.destinationId, p.slot, to, ""))
                Outcome.Ok(saved)
            } ?: throw SlotTaken() // rolls the cancel back: the old post stays as it was
        }

    /** The post, its new slot and its destination; or why it cannot move. */
    private fun target(
        postId: Long,
        person: Person,
        overrides: PermissionOverrides,
        kind: ScheduleKind,
        pick: (PlanDestination, List<Booked>) -> Instant?,
    ): Outcome<Triple<Post, Instant, DestinationView>, ScheduleRefusal> {
        val p = posts.byId(postId) ?: return Outcome.Err(ScheduleRefusal.NOT_FOUND)
        allowed(person, overrides, p)?.let { return Outcome.Err(it) }
        if (!PostStates.machine.canMove(p.state, PostState.CANCELLED)) return Outcome.Err(ScheduleRefusal.WRONG_STATE)
        val d = planDestinations().firstOrNull { it.id == p.destinationId }
        val destination = stores.destination(p.destinationId)
        val schedule = booked(clock.instant()).filterNot { it.destinationId == p.destinationId && it.slot == p.slot }
        val to = d?.let { pick(it, schedule) }
        return when {
            d == null || destination == null -> Outcome.Err(ScheduleRefusal.BREAKS_A_LIMIT)
            to == null -> Outcome.Err(if (kind == ScheduleKind.MOVED) ScheduleRefusal.BREAKS_A_LIMIT else ScheduleRefusal.NO_FREE_SLOT)
            else -> Outcome.Ok(Triple(p, to, destination))
        }
    }

    /** Thrown inside a transaction when the new slot's send key is taken, so the old post is not cancelled after all. */
    private class SlotTaken : IllegalStateException("that day already has this post")

    private fun allowed(person: Person, overrides: PermissionOverrides, p: Post): ScheduleRefusal? {
        val product = stores.products.product(p.productId)
        return when {
            TeamPermissions.check(person, Action.SCHEDULE, overrides) != null -> ScheduleRefusal.NOT_ALLOWED
            product != null && !person.scope.covers(p.language, product.productType) -> ScheduleRefusal.NOT_ALLOWED
            else -> null
        }
    }

    private fun languageOf(destinationId: Long): String? = stores.texts.language(destinationId)?.language

    private fun DestinationView.languageOf(): String = this@Scheduler.languageOf(id).orEmpty()

    companion object {
        /** A slot more than this late is Missed, not sent late. */
        val GRACE: Duration = Duration.ofMinutes(10)
        val QUEUE_AHEAD: Duration = Duration.ofMinutes(15)
        val AWAKE_AHEAD: Duration = Duration.ofMinutes(30)
        val HORIZON: Duration = Duration.ofDays(1)
        val PLAN_EVERY: Duration = Duration.ofMinutes(15)
        const val ACTOR: String = "scheduler"
        private const val BOOKED_DAYS = 8L
    }
}
