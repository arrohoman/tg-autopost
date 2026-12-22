package autopost.pipeline

import autopost.ai.Draft
import autopost.ai.DraftRequest
import autopost.ai.Glossary
import autopost.ai.PromptRules
import autopost.ai.WriterError
import autopost.core.data.DecideResult
import autopost.core.data.DestinationRepository
import autopost.core.data.GlossaryKind
import autopost.core.data.NewPostText
import autopost.core.data.PostText
import autopost.core.data.PostTextRepository
import autopost.core.data.ProductRepository
import autopost.core.domain.DraftCheck
import autopost.core.domain.DraftContext
import autopost.core.domain.DraftProblem
import autopost.core.domain.LaunchLanguages
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionState
import autopost.core.domain.PostTextState
import autopost.core.domain.PostTextStates
import autopost.core.domain.ProductState

/** What the active groups of one language allow. Several groups share one text, so the strictest of them wins. */
data class LanguageNeed(val language: String, val linksAllowed: Boolean, val adminAllows: List<String>)

sealed interface TextError {
    data object NoSuchProduct : TextError

    /** Archived or delisted products get no new words. */
    data class ProductNotPostable(val state: ProductState) : TextError

    /** No active group uses this language, so nothing is written for it (PLAN.md Sprint 7). */
    data object LanguageNotNeeded : TextError

    /** The current words are approved and up to date; a new draft would replace approved words for no reason. */
    data object AlreadyApproved : TextError

    /** A draft is waiting for a person. */
    data object DraftWaiting : TextError

    /** Rejected too often: a person edits the words by hand now. */
    data object EditByHand : TextError

    data class WriterFailed(val error: WriterError) : TextError

    /** Words typed by hand break the same rules a model's words must keep. */
    data class BadWords(val problems: List<DraftProblem>) : TextError
}

data class DraftRunReport(val drafted: Int, val retiredLanguages: Int, val failed: Map<Pair<Long, String>, TextError>)

/**
 * Post texts (PLAN.md Sprint 7): one per product and language, only for languages an active group uses. Changed product
 * words retire the old texts once per language. A rejected text is redrafted at most [PostTextStates.MAX_REDRAFTS] times,
 * then a person edits it by hand. Words always carry {price}; the send step fills it, in US dollars.
 */
class PostTextService(
    private val products: ProductRepository,
    private val texts: PostTextRepository,
    private val destinations: DestinationRepository,
    private val write: suspend (DraftRequest) -> Outcome<Draft, WriterError>,
    /** The owner's sample post (Settings, Sprint 8). Used for style only, and only if it types no price or link itself. */
    private val styleExample: () -> String = { "" },
) {
    /** Languages that active groups use: a valid permission, not paused, a decided language. */
    /**
     * The languages the groups need, read again at most every few seconds: it reads every group, and drafting, previews and
     * approvals ask for it for each post. It only decides what to draft and what a preview warns about; the planner and the
     * send step check each group's rules themselves, so a few seconds' delay never lets anything through.
     */
    fun needs(): Map<String, LanguageNeed> {
        val now = System.nanoTime()
        needsCache?.let { (at, value) -> if (now - at < NEEDS_TTL_NANOS) return value }
        return destinations.batch { readNeeds() }.also { needsCache = now to it }
    }

    @Volatile private var needsCache: Pair<Long, Map<String, LanguageNeed>>? = null

    private fun readNeeds(): Map<String, LanguageNeed> {
        val active = destinations.list().filter { it.permission is PermissionState.Valid && it.pause == null }
        return active.mapNotNull { d ->
            val language = texts.language(d.id)?.language ?: return@mapNotNull null
            if (LaunchLanguages.byCode(language) == null) return@mapNotNull null
            val rules = destinations.rules(d.id)?.effective ?: return@mapNotNull null
            val content = (d.permission as PermissionState.Valid).record.content
            Triple(language, rules.linksAllowed, content)
        }.groupBy { it.first }.mapValues { (language, rows) ->
            LanguageNeed(
                language,
                linksAllowed = rows.all {
                    it.second
                },
                adminAllows = rows.map { it.third }.filter { it.isNotBlank() }.distinct(),
            )
        }
    }

    /** Writes the words for one product and language with the writer chain, if they are needed and allowed. */
    suspend fun draft(productId: Long, language: String, actor: String): Outcome<PostText, TextError> =
        draft(productId, language, actor, needs())

    /** As [draft], with the language needs worked out once for a whole run (they read every group). */
    private suspend fun draft(
        productId: Long,
        language: String,
        actor: String,
        needs: Map<String, LanguageNeed>,
    ): Outcome<PostText, TextError> {
        val product = products.product(productId) ?: return Outcome.Err(TextError.NoSuchProduct)
        val need = needs[language]
        val blocked = when {
            product.state == ProductState.ARCHIVED || product.state == ProductState.DELISTED -> TextError.ProductNotPostable(product.state)
            need == null -> TextError.LanguageNotNeeded
            else -> whyNotDraft(productId, language, product.contentHash, actor)
        }
        if (blocked != null || need == null) return Outcome.Err(blocked ?: TextError.LanguageNotNeeded)
        val glossary = texts.glossary(language)
        val request = DraftRequest(
            title = product.title,
            description = product.description,
            productType = product.productType.name.lowercase().replace('_', ' '),
            language = language,
            glossary = Glossary(glossary[GlossaryKind.KEEP].orEmpty(), glossary[GlossaryKind.AVOID].orEmpty()),
            linksAllowed = need.linksAllowed,
            adminAllows = need.adminAllows.joinToString("; "),
            styleExample = usableStyleExample(),
        )
        return when (val written = write(request)) {
            is Outcome.Err -> Outcome.Err(TextError.WriterFailed(written.error))
            is Outcome.Ok -> save(
                NewPostText(productId, language, "", "", product.contentHash, ""),
                written.value,
                PromptRules.checkContext(request),
                actor,
            )
        }
    }

    /** The chain checks too; this check is the last word before anything is saved. */
    private fun save(target: NewPostText, draft: Draft, context: DraftContext, actor: String): Outcome<PostText, TextError> {
        val problems = DraftCheck.check(draft.text, draft.backTranslation, context)
        if (problems.isNotEmpty()) return Outcome.Err(TextError.BadWords(problems))
        val new = target.copy(text = draft.text, backTranslation = draft.backTranslation, writer = draft.writer)
        return Outcome.Ok(texts.saveDraft(new, actor))
    }

    /** Old texts retired first; then a waiting draft, approved words or too many rejections stop a new draft. */
    private fun whyNotDraft(productId: Long, language: String, contentHash: String, actor: String): TextError? {
        texts.retireStale(productId, contentHash, actor)
        return when {
            texts.current(productId, language)?.state == PostTextState.APPROVED -> TextError.AlreadyApproved
            texts.current(productId, language)?.state == PostTextState.DRAFT -> TextError.DraftWaiting
            texts.rejections(productId, language, contentHash) > PostTextStates.MAX_REDRAFTS -> TextError.EditByHand
            else -> null
        }
    }

    /** A sample that types a price or a link would teach the model to type them: it is left out. */
    private fun usableStyleExample(): String {
        val example = styleExample()
        val problems = DraftCheck.check(example, example, DraftContext(linksAllowed = true))
        return example.takeIf { problems.none { it is DraftProblem.TypedPrice || it is DraftProblem.TypedLink } }.orEmpty()
    }

    /** A person's own words. They keep the same rules, and still need approval like any draft. */
    fun editByHand(productId: Long, language: String, text: String, backTranslation: String, actor: String): Outcome<PostText, TextError> {
        val product = products.product(productId) ?: return Outcome.Err(TextError.NoSuchProduct)
        val need = needs()[language] ?: return Outcome.Err(TextError.LanguageNotNeeded)
        val glossary = texts.glossary(language)
        val keep = glossary[GlossaryKind.KEEP].orEmpty()
        val context = DraftContext(need.linksAllowed, glossary[GlossaryKind.AVOID].orEmpty(), listOf(product.title) + keep, language)
        val problems = DraftCheck.check(text, backTranslation, context)
        if (problems.isNotEmpty()) return Outcome.Err(TextError.BadWords(problems))
        texts.retireStale(productId, product.contentHash, actor)
        return Outcome.Ok(
            texts.saveDraft(NewPostText(productId, language, text, backTranslation, product.contentHash, "person:$actor"), actor),
        )
    }

    fun decide(id: Long, approve: Boolean, actor: String): DecideResult = texts.decide(id, approve, actor)

    /**
     * Drafts every needed language of every active product that has no live words for its current content. One writer
     * call per missing text; errors are reported, never retried in a loop.
     */
    suspend fun draftMissing(actor: String): DraftRunReport {
        val needMap = needs()
        val needs = needMap.keys
        var drafted = 0
        var retired = 0
        val failed = linkedMapOf<Pair<Long, String>, TextError>()
        for (product in products.products().filter { it.state == ProductState.ACTIVE }) {
            retired += texts.retireStale(product.id, product.contentHash, actor).size
            for (language in needs.sorted()) {
                val current = texts.current(product.id, language)
                // Live words, or rejected words waiting for a person to ask for a redraft: nothing to do here.
                if (current != null) continue
                when (val r = draft(product.id, language, actor, needMap)) {
                    is Outcome.Ok -> drafted++
                    is Outcome.Err -> failed[product.id to language] = r.error
                }
            }
        }
        return DraftRunReport(drafted, retired, failed)
    }

    private companion object {
        const val NEEDS_TTL_NANOS = 5_000_000_000L
    }
}
