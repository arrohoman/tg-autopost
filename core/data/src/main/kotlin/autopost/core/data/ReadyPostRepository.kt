package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.DecisionKind
import autopost.core.domain.PostTextState
import autopost.core.domain.ReadyPostState
import autopost.core.domain.ReadyPostStates
import autopost.core.domain.RejectReason
import autopost.core.domain.TemplateRef
import java.time.Clock
import java.time.Instant
import autopost.core.data.db.Decision_event as EventRow
import autopost.core.data.db.Ready_post as PostRow

/** One frozen post: a text version and a template version, waiting for or holding a decision. */
data class ReadyPost(
    val id: Long,
    val productId: Long,
    val language: String,
    val postTextId: Long,
    val template: TemplateRef?,
    val contentHash: String,
    val state: ReadyPostState,
    val createdAt: Instant,
    val decidedBy: String?,
    val decidedAt: Instant?,
)

/** A decision event (Phase 7 learns from these). Words only: never a Telegram message or anything about a member. */
data class DecisionEvent(
    val id: Long,
    val at: Instant,
    val actor: String,
    val kind: DecisionKind,
    val readyPostId: Long,
    val postTextId: Long,
    val reason: RejectReason?,
    val note: String,
    val aiText: String?,
    val finalText: String?,
)

/** What a decision changed, or why it changed nothing. */
sealed interface ReadyDecision {
    data class Done(val post: ReadyPost) : ReadyDecision

    data object NotFound : ReadyDecision

    /** The first decision wins (guardrail 8): this post was already decided, or went stale. */
    data class AlreadyDecided(val state: ReadyPostState) : ReadyDecision

    /** The words or the product changed after the post was frozen: it went stale instead. */
    data object OutOfDate : ReadyDecision
}

/** What a new ready post freezes. [contentHash] covers all of it (see ReadyPostStates.contentHash). */
data class NewReadyPost(
    val productId: Long,
    val language: String,
    val postTextId: Long,
    val template: TemplateRef?,
    val contentHash: String,
)

/** A reject or a redraft request: the chip is required, the note is optional. */
data class RejectNote(val reason: RejectReason, val note: String = "")

/**
 * Ready posts (PLAN.md Sprint 8). A post is frozen when made and never edited; a change to its words, template or product
 * makes a new one and the old one goes stale. The database refuses a second decision too (a trigger), so two people
 * pressing at once cannot both win.
 */
class ReadyPostRepository(
    private val db: AutopostDatabase,
    private val clock: Clock,
    private val audit: AuditLog,
    private val texts: PostTextRepository,
) {
    private val q get() = db.readyPostQueries

    /**
     * Freezes the text and template as a waiting post, unless the same content is already frozen and not stale (then that
     * one is returned: a waiting or approved post stays as it is, and a rejected post is not offered again). Content whose
     * only post went stale (a product that sold out and came back) is frozen again as a new waiting post. Other posts of
     * the product and language go stale.
     */
    fun freeze(new: NewReadyPost, actor: String): ReadyPost = DbLock.run {
        db.transactionWithResult {
            q.liveByHash(new.contentHash).executeAsOneOrNull()?.let { return@transactionWithResult post(it) }
            q.forProduct(new.productId).executeAsList()
                .filter { it.language == new.language && it.state != ReadyPostState.STALE.name }
                .forEach { stale(it) }
            val t = new.template
            q.insertPost(
                new.productId,
                new.language,
                new.postTextId,
                t?.id,
                t?.version?.toLong(),
                t?.layoutHash,
                new.contentHash,
                clock.millis(),
            )
            val id = q.lastInsertedId().executeAsOne()
            val what = t?.let { "text ${new.postTextId}, template ${it.id} v${it.version}" } ?: "text ${new.postTextId}, no template"
            audit.append(actor, "ready_post.frozen", "product:${new.productId}", "${new.language}: $what")
            post(q.byId(id).executeAsOne())
        }
    }

    /** Marks a post stale, if the table allows it from where it is. Returns false otherwise. */
    fun markStale(id: Long, actor: String, why: String): Boolean = DbLock.run {
        db.transactionWithResult {
            val row = q.byId(id).executeAsOneOrNull() ?: return@transactionWithResult false
            if (!ReadyPostStates.machine.canMove(
                    ReadyPostState.valueOf(row.state),
                    ReadyPostState.STALE,
                )
            ) {
                return@transactionWithResult false
            }
            stale(row)
            audit.append(actor, "ready_post.stale", "product:${row.product_id}", "${row.language} post $id: $why")
            true
        }
    }

    /**
     * Approves a waiting post, and its words with it, in one transaction with its decision event. [contentHashNow] is the
     * hash the post would have if frozen now: a different one means something changed, and the post goes stale instead.
     */
    fun approve(id: Long, contentHashNow: String, actor: String): ReadyDecision = decide(id) { row ->
        if (row.content_hash != contentHashNow) {
            stale(row)
            audit.append(actor, "ready_post.out_of_date", "product:${row.product_id}", "${row.language} post $id")
            return@decide ReadyDecision.OutOfDate
        }
        val text = texts.byId(row.post_text_id)
        when (text?.state) {
            PostTextState.DRAFT -> when (texts.decide(row.post_text_id, approve = true, actor = actor)) {
                is DecideResult.Done -> Unit
                // The text could not be approved (its product changed): nothing is approved, the post goes stale.
                else -> {
                    stale(row)
                    return@decide ReadyDecision.OutOfDate
                }
            }
            PostTextState.APPROVED -> Unit
            else -> {
                stale(row)
                return@decide ReadyDecision.OutOfDate
            }
        }
        setDecision(row, ReadyPostState.APPROVED, actor)
        event(row, DecisionKind.APPROVED, actor)
        null
    }

    /**
     * Rejects a waiting post with its reason chip. When the reason is about the words and they are still a draft, the
     * words are rejected too; a bad image leaves the words alone.
     */
    fun reject(id: Long, note: RejectNote, actor: String): ReadyDecision = decide(id) { row ->
        val text = texts.byId(row.post_text_id)
        if (note.reason.blamesWords && text?.state == PostTextState.DRAFT) texts.decide(row.post_text_id, approve = false, actor = actor)
        setDecision(row, ReadyPostState.REJECTED, actor)
        event(row, DecisionKind.REJECTED, actor, Detail(note))
        null
    }

    /** A person asks for new words. Recorded only: whoever may reject then decides. */
    fun requestRedraft(id: Long, note: RejectNote, actor: String): Boolean = DbLock.run {
        db.transactionWithResult {
            val row = q.byId(id).executeAsOneOrNull() ?: return@transactionWithResult false
            if (row.state != ReadyPostState.WAITING.name) return@transactionWithResult false
            event(row, DecisionKind.REDRAFT_REQUESTED, actor, Detail(note))
            audit.append(actor, "ready_post.redraft_requested", "product:${row.product_id}", "${row.language} post $id: ${note.reason}")
            true
        }
    }

    /** A person changed the words: the old post goes stale and the event keeps both texts side by side. */
    fun recordEdit(oldPostId: Long, aiText: String, finalText: String, actor: String): Boolean = DbLock.run {
        db.transactionWithResult {
            val row = q.byId(oldPostId).executeAsOneOrNull() ?: return@transactionWithResult false
            if (ReadyPostStates.machine.canMove(ReadyPostState.valueOf(row.state), ReadyPostState.STALE)) stale(row)
            event(row, DecisionKind.EDITED, actor, Detail(aiText = aiText, finalText = finalText))
            audit.append(actor, "ready_post.edited", "product:${row.product_id}", "${row.language} post $oldPostId")
            true
        }
    }

    /** Runs [block] as one transaction: everything in it is saved together, or nothing is. */
    fun <T> atomically(block: () -> T): T = DbLock.run { db.transactionWithResult { block() } }

    fun byId(id: Long): ReadyPost? = DbLock.run { q.byId(id).executeAsOneOrNull()?.let(::post) }

    fun waiting(): List<ReadyPost> = DbLock.run { q.waiting().executeAsList().map(::post) }

    fun live(): List<ReadyPost> = DbLock.run { q.live().executeAsList().map(::post) }

    fun forProduct(productId: Long): List<ReadyPost> = DbLock.run { q.forProduct(productId).executeAsList().map(::post) }

    fun events(readyPostId: Long): List<DecisionEvent> = DbLock.run { q.eventsFor(readyPostId).executeAsList().map(::toEvent) }

    fun eventCount(): Long = DbLock.run { q.eventCount().executeAsOne() }

    private fun decide(id: Long, body: (PostRow) -> ReadyDecision?): ReadyDecision = DbLock.run {
        db.transactionWithResult {
            val row = q.byId(id).executeAsOneOrNull() ?: return@transactionWithResult ReadyDecision.NotFound
            val from = ReadyPostState.valueOf(row.state)
            if (from != ReadyPostState.WAITING) return@transactionWithResult ReadyDecision.AlreadyDecided(from)
            body(row) ?: ReadyDecision.Done(post(q.byId(id).executeAsOne()))
        }
    }

    private fun setDecision(row: PostRow, to: ReadyPostState, actor: String) {
        check(ReadyPostStates.machine.canMove(ReadyPostState.valueOf(row.state), to)) { "ready post ${row.id} cannot move to $to" }
        q.setDecision(to.name, actor, clock.millis(), row.id)
        audit.append(
            actor,
            "ready_post.${to.name.lowercase()}",
            "product:${row.product_id}",
            "${row.language} post ${row.id} ${row.content_hash}",
        )
    }

    private fun stale(row: PostRow) {
        check(ReadyPostStates.machine.canMove(ReadyPostState.valueOf(row.state), ReadyPostState.STALE)) {
            "ready post ${row.id} is already stale"
        }
        q.markStale(row.id)
    }

    /** What an event adds: the reason chip of a reject, or both texts of an edit. */
    private class Detail(val note: RejectNote? = null, val aiText: String? = null, val finalText: String? = null)

    private fun event(row: PostRow, kind: DecisionKind, actor: String, detail: Detail = Detail()) {
        q.addEvent(
            clock.millis(), actor, kind.name, row.id, row.post_text_id, row.product_id, row.language, row.template_id, row.template_version,
            detail.note?.reason?.name, detail.note?.note?.take(MAX_NOTE).orEmpty(), detail.aiText, detail.finalText,
        )
    }

    private fun post(r: PostRow) = ReadyPost(
        id = r.id,
        productId = r.product_id,
        language = r.language,
        postTextId = r.post_text_id,
        template = r.template_id?.let { id -> TemplateRef(id, r.template_version?.toInt() ?: 0, r.layout_hash.orEmpty()) },
        contentHash = r.content_hash,
        state = ReadyPostState.valueOf(r.state),
        createdAt = Instant.ofEpochMilli(r.created_at_ms),
        decidedBy = r.decided_by,
        decidedAt = r.decided_at_ms?.let(Instant::ofEpochMilli),
    )

    private fun toEvent(r: EventRow) = DecisionEvent(
        id = r.id,
        at = Instant.ofEpochMilli(r.at_ms),
        actor = r.actor,
        kind = DecisionKind.valueOf(r.kind),
        readyPostId = r.ready_post_id,
        postTextId = r.post_text_id,
        reason = r.reason?.let(RejectReason::valueOf),
        note = r.note,
        aiText = r.ai_text,
        finalText = r.final_text,
    )

    private companion object {
        const val MAX_NOTE = 500
    }
}
