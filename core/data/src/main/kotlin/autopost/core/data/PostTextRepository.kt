package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.LanguageSource
import autopost.core.domain.PostTextState
import autopost.core.domain.PostTextStates
import java.time.Clock
import java.time.Instant
import autopost.core.data.db.Community_language as LanguageRow
import autopost.core.data.db.Post_text as TextRow

/** One saved version of a product's words in one language. The words are never edited: a change is a new version. */
data class PostText(
    val id: Long,
    val productId: Long,
    val language: String,
    val version: Int,
    val text: String,
    val backTranslation: String,
    val contentHash: String,
    val state: PostTextState,
    val writer: String,
    val createdAt: Instant,
    val decidedBy: String?,
    val decidedAt: Instant?,
)

data class NewPostText(
    val productId: Long,
    val language: String,
    val text: String,
    val backTranslation: String,
    val contentHash: String,
    /** "ollama:…", "gemini:…", "claude:…", or "person:<who>" for words typed by hand. */
    val writer: String,
)

enum class GlossaryKind { KEEP, AVOID }

/** A group's language: decided, or waiting for the owner, with the totals it came from. Never any message text. */
data class GroupLanguage(
    val communityId: Long,
    val language: String?,
    val source: LanguageSource?,
    val askReason: String?,
    val suggestions: List<String>,
    val totals: Map<String, Int>,
    val undetermined: Int,
    val checkedAt: Instant?,
)

sealed interface DecideResult {
    data class Done(val text: PostText) : DecideResult

    /** The text is not a draft any more: the first decision wins (guardrail 8). */
    data class AlreadyDecided(val state: PostTextState) : DecideResult

    data object NotFound : DecideResult

    /** The product's words changed after this text was written: it is retired, never approved (guardrail 14). */
    data object OutOfDate : DecideResult
}

/** Post texts, glossaries and group languages (PLAN.md Sprint 7). */
class PostTextRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    private val q get() = db.postTextQueries

    /** Saves new words as the next version, a draft. Older drafts of the language are retired: one draft at a time. */
    fun saveDraft(new: NewPostText, actor: String): PostText = DbLock.run {
        db.transactionWithResult {
            q.liveTexts(new.productId, new.language).executeAsList().filter { it.state == PostTextState.DRAFT.name }
                .forEach(::retireRow)
            val version = q.nextVersion(new.productId, new.language).executeAsOne()
            q.insertText(new.productId, new.language, version, new.text, new.backTranslation, new.contentHash, new.writer, clock.millis())
            val id = q.lastInsertedId().executeAsOne()
            audit.append(actor, "post_text.drafted", "product:${new.productId}", "${new.language} v$version by ${new.writer}")
            text(q.textById(id).executeAsOne())
        }
    }

    /** Approves or rejects a draft. Only a draft can be decided, and only once. */
    fun decide(id: Long, approve: Boolean, actor: String): DecideResult = DbLock.run {
        db.transactionWithResult {
            val row = q.textById(id).executeAsOneOrNull() ?: return@transactionWithResult DecideResult.NotFound
            val from = PostTextState.valueOf(row.state)
            val to = if (approve) PostTextState.APPROVED else PostTextState.REJECTED
            if (!PostTextStates.machine.canMove(from, to)) return@transactionWithResult DecideResult.AlreadyDecided(from)
            if (approve && row.content_hash != currentHash(row.product_id)) {
                retireRow(row)
                audit.append(actor, "post_text.out_of_date", "product:${row.product_id}", "${row.language} v${row.version}")
                return@transactionWithResult DecideResult.OutOfDate
            }
            if (approve) {
                // One approved text per product and language: the one it replaces is retired.
                q.liveTexts(row.product_id, row.language).executeAsList().filter { it.state == PostTextState.APPROVED.name }
                    .forEach(::retireRow)
            }
            q.setState(to.name, actor, clock.millis(), id)
            audit.append(actor, "post_text.${to.name.lowercase()}", "product:${row.product_id}", "${row.language} v${row.version}")
            DecideResult.Done(text(q.textById(id).executeAsOne()))
        }
    }

    /**
     * The product's words changed: every live text written for another content hash is retired, once per language.
     * Returns the languages whose texts were retired.
     */
    fun retireStale(productId: Long, contentHash: String, actor: String): Set<String> = DbLock.run {
        db.transactionWithResult {
            val stale = q.textsFor(productId).executeAsList()
                .filter { it.state != PostTextState.RETIRED.name && it.content_hash != contentHash }
            stale.forEach(::retireRow)
            val languages = stale.map { it.language }.toSortedSet()
            if (languages.isNotEmpty()) {
                audit.append(
                    actor,
                    "post_text.retired",
                    "product:$productId",
                    "words changed: ${languages.joinToString(",")}",
                )
            }
            languages
        }
    }

    fun current(productId: Long, language: String): PostText? = DbLock.run {
        q.currentText(productId, language).executeAsOneOrNull()?.let(::text)
    }

    /** The approved words for the product as it is now. Words approved for older product details do not count. */
    fun approved(productId: Long, language: String): PostText? = DbLock.run {
        val hash = currentHash(productId)
        q.liveTexts(productId, language).executeAsList()
            .lastOrNull { it.state == PostTextState.APPROVED.name && it.content_hash == hash }?.let(::text)
    }

    fun all(productId: Long): List<PostText> = DbLock.run { q.textsFor(productId).executeAsList().map(::text) }

    fun byId(id: Long): PostText? = DbLock.run { q.textById(id).executeAsOneOrNull()?.let(::text) }

    /** How many times the words for this product, language and content were rejected. */
    fun rejections(productId: Long, language: String, contentHash: String): Long = DbLock.run {
        q.rejectedCount(productId, language, contentHash).executeAsOne()
    }

    // ---- glossary

    fun glossary(language: String): Map<GlossaryKind, List<String>> = DbLock.run {
        q.glossary(language).executeAsList().groupBy({ GlossaryKind.valueOf(it.kind) }, { it.term })
    }

    fun addTerm(language: String, term: String, kind: GlossaryKind, actor: String): Unit = DbLock.run {
        db.transaction {
            q.addTerm(language, term.trim(), kind.name)
            audit.append(actor, "glossary.added", "language:$language", "${kind.name.lowercase()}: ${term.trim()}")
        }
    }

    fun removeTerm(language: String, term: String, kind: GlossaryKind, actor: String): Unit = DbLock.run {
        db.transaction {
            q.removeTerm(language, term, kind.name)
            audit.append(actor, "glossary.removed", "language:$language", "${kind.name.lowercase()}: $term")
        }
    }

    // ---- group languages (totals only)

    fun language(communityId: Long): GroupLanguage? = DbLock.run { q.languageOf(communityId).executeAsOneOrNull()?.let(::language) }

    fun languages(): List<GroupLanguage> = DbLock.run { q.allLanguages().executeAsList().map(::language) }

    fun saveLanguage(value: GroupLanguage, actor: String): Unit = DbLock.run {
        db.transaction {
            q.saveLanguage(
                value.communityId,
                value.language,
                value.source?.name,
                value.askReason,
                value.suggestions.joinToString(","),
                value.totals.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" },
                value.undetermined.toLong(),
                value.checkedAt?.toEpochMilli(),
            )
            val what = value.language?.let { "$it (${value.source?.name?.lowercase()})" } ?: "ask the owner: ${value.askReason}"
            audit.append(actor, "community.language", "community:${value.communityId}", what)
        }
    }

    private fun currentHash(productId: Long): String? = db.productQueries.productById(productId).executeAsOneOrNull()?.content_hash

    /** Every retirement goes through the table: no move happens that the table does not allow. */
    private fun retireRow(row: TextRow) {
        val from = PostTextState.valueOf(row.state)
        check(PostTextStates.machine.canMove(from, PostTextState.RETIRED)) { "post text ${row.id} cannot move from $from to RETIRED" }
        q.retire(row.id)
    }

    private fun text(r: TextRow) = PostText(
        r.id, r.product_id, r.language, r.version.toInt(), r.text, r.back_translation, r.content_hash, PostTextState.valueOf(r.state),
        r.writer, Instant.ofEpochMilli(r.created_at_ms), r.decided_by, r.decided_at_ms?.let(Instant::ofEpochMilli),
    )

    private fun language(r: LanguageRow) = GroupLanguage(
        communityId = r.community_id,
        language = r.language,
        source = r.source?.let(LanguageSource::valueOf),
        askReason = r.ask_reason,
        suggestions = r.suggestions.split(",").filter { it.isNotBlank() },
        totals = r.totals.split(",").filter { "=" in it }.associate { it.substringBefore("=") to it.substringAfter("=").toInt() },
        undetermined = r.undetermined.toInt(),
        checkedAt = r.checked_at_ms?.let(Instant::ofEpochMilli),
    )
}
