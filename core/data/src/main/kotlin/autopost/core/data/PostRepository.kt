package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.PostState
import autopost.core.domain.PostStates
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import autopost.core.data.db.Post as PostRow
import autopost.core.data.db.Schedule_event as EventRow
import autopost.core.data.db.Send_log as LogRow

/** One post: a ready post to one destination in one slot. */
data class Post(
    val id: Long,
    val readyPostId: Long,
    val destinationId: Long,
    val accountId: Long,
    val productId: Long,
    val language: String,
    val slot: Instant,
    val slotDate: LocalDate,
    val sendKey: String,
    val state: PostState,
    val stateAt: Instant,
    val reason: String?,
    val filledText: String?,
    val imageFile: String?,
    val dryRun: Boolean,
    val sentAt: Instant?,
)

data class NewPost(
    val readyPostId: Long,
    val destinationId: Long,
    val accountId: Long,
    val productId: Long,
    val language: String,
    val slot: Instant,
    val slotDate: LocalDate,
    val sendKey: String,
    val dryRun: Boolean,
)

/** One line of the send log export. */
data class SendLogLine(val at: Instant, val mode: String, val postId: Long, val destinationId: Long, val accountId: Long, val text: String)

/** What the send log says was sent, or would have been in dry run. */
data class SendLogEntry(
    val postId: Long,
    val at: Instant,
    val mode: String,
    val text: String,
    val imageFile: String?,
    val imageSha256: String?,
)

/** A schedule decision a person made (Phase 7 learns from these). */
enum class ScheduleKind { MOVED, PUSHED, SKIPPED, HELD, RELEASED, CANCELLED, DROPPED, REPLANNED }

data class ScheduleEvent(
    val at: Instant,
    val actor: String,
    val kind: ScheduleKind,
    val postId: Long?,
    val productId: Long,
    val destinationId: Long?,
    val from: Instant?,
    val to: Instant?,
    val note: String,
)

/**
 * Posts (PLAN.md Sprint 10). Every state change goes through the post state table, in one transaction. A send key is
 * unique among posts that hold one (guardrail 13), so a planner run twice, or two planners, can never make a second
 * post for the same ready post, destination and day. What was sent is never changed (a trigger), and the send log and
 * the schedule events are append-only.
 */
@Suppress("TooManyFunctions") // One function per post change, plus the send log, the waits and the schedule events.
class PostRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    private val q get() = db.postQueries

    /** The Telegram message a live post became, so its results can be read later (Sprint 13). */
    fun rememberMessage(postId: Long, chatId: Long, messageId: Long): Unit = DbLock.run {
        db.metricsQueries.rememberMessage(postId, chatId, messageId)
    }

    /** Saves new planned posts in one transaction. A post whose send key is already held is left out. */
    fun plan(posts: List<NewPost>, actor: String): List<Post> = DbLock.run {
        db.transactionWithResult {
            val now = clock.millis()
            val saved = posts.filter { q.keyTaken(it.sendKey).executeAsOne() == 0L }.map { n ->
                q.insertPost(
                    n.readyPostId, n.destinationId, n.accountId, n.productId, n.language, n.slot.toEpochMilli(), n.slotDate.toString(),
                    n.sendKey, now, if (n.dryRun) 1 else 0, now,
                )
                post(q.byId(q.lastInsertedId().executeAsOne()).executeAsOne())
            }
            if (saved.isNotEmpty()) audit.append(actor, "post.planned", "posts", "${saved.size} planned")
            saved
        }
    }

    /**
     * Moves a post through the table. Returns the post as it is now, or null when the table does not allow the move from
     * where the post is (someone or something moved it first).
     */
    fun move(id: Long, to: PostState, reason: String?, actor: String): Post? = DbLock.run {
        db.transactionWithResult {
            val row = q.byId(id).executeAsOneOrNull() ?: return@transactionWithResult null
            val from = PostState.valueOf(row.state)
            if (!PostStates.machine.canMove(from, to)) return@transactionWithResult null
            if (to == PostState.SENT) q.markSent(clock.millis(), clock.millis(), id) else q.setState(to.name, clock.millis(), reason, id)
            if (to !in ROUTINE) audit.append(actor, "post.${to.name.lowercase()}", "post:$id", reason.orEmpty())
            post(q.byId(id).executeAsOne())
        }
    }

    /** The exact words and image that go out (or would, in dry run). Only while the post is being filled. */
    fun fill(id: Long, text: String, imageFile: String?, dryRun: Boolean): Unit = DbLock.run {
        q.fill(text, imageFile, if (dryRun) 1 else 0, id)
    }

    /** When the account last sent (or began to send) a post, or null: the gap between its posts holds at send time too. */
    fun lastSendAt(accountId: Long): Instant? = DbLock.run {
        q.lastSendAt(accountId).executeAsOneOrNull()?.MAX?.let(Instant::ofEpochMilli)
    }

    /** Telegram asked this account to wait (a flood wait): nothing it sends goes before [until]. Only ever made longer. */
    fun waitAccount(accountId: Long, until: Instant, actor: String): Unit = DbLock.run {
        db.transaction {
            val current = q.accountWait(accountId).executeAsOneOrNull()
            if (current == null || until.toEpochMilli() > current) q.setAccountWait(accountId, until.toEpochMilli())
            audit.append(actor, "account.flood_wait", "account:$accountId", "until $until")
        }
    }

    fun accountWaitUntil(accountId: Long): Instant? = DbLock.run {
        q.accountWait(accountId).executeAsOneOrNull()?.let(Instant::ofEpochMilli)
    }

    /** Slow mode in a group: nothing goes there before [until]. Only ever made longer. */
    fun waitDestination(destinationId: Long, until: Instant, actor: String): Unit = DbLock.run {
        db.transaction {
            val current = q.destinationWait(destinationId).executeAsOneOrNull()
            if (current == null || until.toEpochMilli() > current) q.setDestinationWait(destinationId, until.toEpochMilli())
            audit.append(actor, "destination.slow_mode_wait", "community:$destinationId", "until $until")
        }
    }

    fun destinationWaitUntil(destinationId: Long): Instant? = DbLock.run {
        q.destinationWait(destinationId).executeAsOneOrNull()?.let(Instant::ofEpochMilli)
    }

    fun logSend(entry: SendLogEntry): Unit = DbLock.run {
        q.logSend(entry.postId, entry.at.toEpochMilli(), entry.mode, entry.text, entry.imageFile, entry.imageSha256)
    }

    fun sendLog(postId: Long): List<SendLogEntry> = DbLock.run {
        q.sendLogFor(postId).executeAsList().map(::logEntry)
    }

    /** The send log since [since], for the CSV export: when, dry run or live, which post, group and account, and the words. */
    fun sendLogSince(since: Instant): List<SendLogLine> = DbLock.run {
        q.sendLogSince(since.toEpochMilli()).executeAsList().map {
            SendLogLine(Instant.ofEpochMilli(it.at_ms), it.mode, it.post_id, it.destination_id, it.account_id, it.text)
        }
    }

    fun sendLogCount(): Long = DbLock.run { q.sendLogCount().executeAsOne() }

    fun byId(id: Long): Post? = DbLock.run { q.byId(id).executeAsOneOrNull()?.let(::post) }

    fun inStates(states: Collection<PostState>): List<Post> = DbLock.run { q.inStates(states.map { it.name }).executeAsList().map(::post) }

    fun between(from: Instant, until: Instant): List<Post> = DbLock.run {
        q.between(from.toEpochMilli(), until.toEpochMilli()).executeAsList().map(::post)
    }

    fun addEvent(e: ScheduleEvent): Unit = DbLock.run {
        q.addEvent(
            e.at.toEpochMilli(), e.actor, e.kind.name, e.postId, e.productId, e.destinationId, e.from?.toEpochMilli(), e.to?.toEpochMilli(),
            e.note.take(MAX_NOTE),
        )
    }

    fun events(postId: Long): List<ScheduleEvent> = DbLock.run { q.eventsFor(postId).executeAsList().map(::event) }

    fun allEvents(): List<ScheduleEvent> = DbLock.run { q.allEvents().executeAsList().map(::event) }

    /** Runs [block] as one transaction. */
    fun <T> atomically(block: () -> T): T = DbLock.run { db.transactionWithResult { block() } }

    private fun post(r: PostRow) = Post(
        id = r.id,
        readyPostId = r.ready_post_id,
        destinationId = r.destination_id,
        accountId = r.account_id,
        productId = r.product_id,
        language = r.language,
        slot = Instant.ofEpochMilli(r.slot_at_ms),
        slotDate = LocalDate.parse(r.slot_date),
        sendKey = r.send_key,
        state = PostState.valueOf(r.state),
        stateAt = Instant.ofEpochMilli(r.state_at_ms),
        reason = r.reason,
        filledText = r.filled_text,
        imageFile = r.image_file,
        dryRun = r.dry_run == 1L,
        sentAt = r.sent_at_ms?.let(Instant::ofEpochMilli),
    )

    private fun logEntry(r: LogRow) = SendLogEntry(r.post_id, Instant.ofEpochMilli(r.at_ms), r.mode, r.text, r.image_file, r.image_sha256)

    private fun event(r: EventRow) = ScheduleEvent(
        at = Instant.ofEpochMilli(r.at_ms),
        actor = r.actor,
        kind = ScheduleKind.valueOf(r.kind),
        postId = r.post_id,
        productId = r.product_id,
        destinationId = r.destination_id,
        from = r.from_ms?.let(Instant::ofEpochMilli),
        to = r.to_ms?.let(Instant::ofEpochMilli),
        note = r.note,
    )

    private companion object {
        /** Steps that happen for every post and add nothing to the audit log. */
        val ROUTINE = setOf(PostState.QUEUED, PostState.FILLED, PostState.SENDING)
        const val MAX_NOTE = 500
    }
}
