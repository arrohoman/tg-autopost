package autopost.pipeline

import autopost.core.data.CatalogProduct
import autopost.core.data.DecisionEvent
import autopost.core.data.DestinationRepository
import autopost.core.data.GlossaryKind
import autopost.core.data.ImageRepository
import autopost.core.data.NewReadyPost
import autopost.core.data.PostText
import autopost.core.data.PostTextRepository
import autopost.core.data.ProductRepository
import autopost.core.data.ReadyDecision
import autopost.core.data.ReadyPost
import autopost.core.data.ReadyPostRepository
import autopost.core.data.RejectNote
import autopost.core.domain.Action
import autopost.core.domain.AppSettings
import autopost.core.domain.DecisionKind
import autopost.core.domain.DraftCheck
import autopost.core.domain.DraftContext
import autopost.core.domain.DraftProblem
import autopost.core.domain.EffectiveRules
import autopost.core.domain.Outcome
import autopost.core.domain.PermissionOverrides
import autopost.core.domain.PermissionState
import autopost.core.domain.Person
import autopost.core.domain.PlatformPreview
import autopost.core.domain.PostTextState
import autopost.core.domain.PreviewInput
import autopost.core.domain.PreviewRules
import autopost.core.domain.PreviewWarning
import autopost.core.domain.PriceText
import autopost.core.domain.ProductState
import autopost.core.domain.ReadyPostState
import autopost.core.domain.ReadyPostStates
import autopost.core.domain.Refusal
import autopost.core.domain.TeamPermissions
import autopost.core.domain.TemplateRef
import autopost.core.domain.kit.PriceRules
import java.nio.file.Path
import java.time.Instant

/** Why a press on a ready post did nothing. */
sealed interface ReadyError {
    data class Refused(val refusal: Refusal) : ReadyError

    data object NotFound : ReadyError

    /** The first decision wins (guardrail 8). */
    data class AlreadyDecided(val state: ReadyPostState) : ReadyError

    /** The words, template or product changed: the post went stale and a new one waits. */
    data object OutOfDate : ReadyError

    /** A preview warning stops approval (an over-long caption, words that break a rule, a link Settings lacks). */
    data class Blocked(val warnings: List<PreviewWarning>) : ReadyError

    /** A redraft is about the words: a bad image is fixed in the template, not by new words. */
    data object RedraftNeedsWordsReason : ReadyError

    data class Words(val error: TextError) : ReadyError

    /** The product is not active, or a person paused its posting: nothing of it is approved until that changes. */
    data object ProductNotPostable : ReadyError
}

/** What one destination that would get this post allows. */
data class DestinationRules(val title: String, val rules: EffectiveRules)

/** Everything the preview panel shows for one ready post. */
data class Preview(
    val post: ReadyPost,
    val product: CatalogProduct,
    val text: PostText,
    val platforms: List<PlatformPreview>,
    val warnings: List<PreviewWarning>,
    val ruleProblems: List<DraftProblem>,
    /** The image already drawn for this post, if any. */
    val image: Path?,
    val lastCheckedAt: Instant?,
    val failedLoads: Int,
    val notFoundLoads: Int,
    val destinations: List<DestinationRules>,
    /** Every language of the product: its newest ready post's state. */
    val languages: Map<String, ReadyPostState>,
    val events: List<DecisionEvent>,
)

/** One row of the approval queue. */
data class QueueItem(val post: ReadyPost, val productTitle: String, val writer: String, val redraftAsked: Boolean)

/**
 * Ready posts and the approval queue (PLAN.md Sprint 8). Every press checks the person's permission, scope and, for an
 * approval, no-self-approval and the preview's blocking warnings, then the repository makes the change and its decision
 * event in one transaction. The first decision wins.
 */
/** The stores a ready post is made from. */
class ReadyPostStores(
    val products: ProductRepository,
    val texts: PostTextRepository,
    val posts: ReadyPostRepository,
    val images: ImageRepository,
    val destinations: DestinationRepository,
)

@Suppress("TooManyFunctions") // One function per press the queue offers.
class ReadyPostService(
    stores: ReadyPostStores,
    private val postTexts: PostTextService,
    private val settings: () -> AppSettings,
    private val overrides: () -> PermissionOverrides,
    /** Where drawn images are, to show the real one. Null shows none. */
    private val imagesDir: Path? = null,
    /** Telegram's caption limit from TDLib (`message_caption_length_max`), when an account is connected. */
    private val captionLimit: () -> Int = { PreviewRules.TELEGRAM_CAPTION_LIMIT },
) {
    private val products = stores.products
    private val texts = stores.texts
    private val posts = stores.posts
    private val images = stores.images
    private val destinations = stores.destinations

    /**
     * Freezes the current words of every active product, in every language a group needs, with the default template.
     * Posts whose words, template or product changed go stale. Returns how many posts wait for a decision.
     */
    fun refresh(actor: String): Int {
        val needed = postTexts.needs().keys
        products.products().forEach { refreshOne(it, needed, actor) }
        return posts.waiting().size
    }

    /** The same as [refresh], for one product: used at once when a person pauses or archives it. */
    fun refreshProduct(productId: Long, actor: String) {
        products.product(productId)?.let { refreshOne(it, postTexts.needs().keys, actor) }
    }

    /** Products a person paused (from the bot's failed-check alert) that this person may resume. */
    fun pausedProducts(person: Person): List<CatalogProduct> = if (TeamPermissions.allows(person, Action.PAUSE, overrides())) {
        products.pausedProducts().filter { person.scope.coversProduct(it.productType) }
    } else {
        emptyList()
    }

    /** Resumes a paused product's posting; its current words are frozen again at once. */
    fun resumeProduct(productId: Long, person: Person): Outcome<Unit, ReadyError> {
        val product = products.product(productId) ?: return Outcome.Err(ReadyError.NotFound)
        TeamPermissions.check(person, Action.PAUSE, overrides())?.let { return Outcome.Err(ReadyError.Refused(it)) }
        if (!person.scope.coversProduct(product.productType)) return Outcome.Err(ReadyError.Refused(Refusal.OUT_OF_SCOPE))
        if (!products.resumePosting(productId, person.id)) return Outcome.Err(ReadyError.NotFound)
        refreshProduct(productId, person.id)
        return Outcome.Ok(Unit)
    }

    /** Refresh pressed by a person: they must be able to see the queue. */
    fun refreshFor(person: Person): Outcome<Int, ReadyError> {
        TeamPermissions.check(person, Action.VIEW_QUEUE, overrides())?.let { return Outcome.Err(ReadyError.Refused(it)) }
        return Outcome.Ok(refresh(person.id))
    }

    /**
     * A product that cannot post (not active, or its posting paused) loses its waiting and approved posts; a rejected post
     * stays rejected, so the same content is not offered again when the product comes back. Otherwise the current words
     * are frozen, and any other post of that language goes stale.
     */
    private fun refreshOne(product: CatalogProduct, needed: Set<String>, actor: String) {
        val canPost = postable(product)
        val languages = needed + posts.forProduct(product.id).filter { it.state != ReadyPostState.STALE }.map { it.language }
        for (language in languages) {
            val frozen = if (canPost && language in needed) freezeNow(product, language, actor) else null
            posts.forProduct(product.id)
                .filter { it.language == language && it.id != frozen?.id }
                .filter { if (canPost) it.state != ReadyPostState.STALE else it.state in LIVE }
                .forEach { posts.markStale(it.id, actor, if (canPost) "replaced" else "product not active or paused") }
        }
    }

    private fun postable(product: CatalogProduct) = product.state == ProductState.ACTIVE && !products.postingPaused(product.id)

    /** The waiting posts this person may see, in a stable order. */
    fun queue(person: Person): List<QueueItem> {
        if (TeamPermissions.check(person, Action.VIEW_QUEUE, overrides()) != null) return emptyList()
        return posts.waiting().mapNotNull { post ->
            val product = products.product(post.productId) ?: return@mapNotNull null
            if (!person.scope.covers(post.language, product.productType)) return@mapNotNull null
            val text = texts.byId(post.postTextId) ?: return@mapNotNull null
            QueueItem(post, product.title, text.writer, posts.events(post.id).any { it.kind == DecisionKind.REDRAFT_REQUESTED })
        }
    }

    fun preview(id: Long, person: Person): Outcome<Preview, ReadyError> {
        val post = posts.byId(id) ?: return Outcome.Err(ReadyError.NotFound)
        val product = products.product(post.productId) ?: return Outcome.Err(ReadyError.NotFound)
        val text = texts.byId(post.postTextId) ?: return Outcome.Err(ReadyError.NotFound)
        TeamPermissions.check(person, Action.VIEW_QUEUE, overrides(), target(post, product, text))?.let {
            return Outcome.Err(ReadyError.Refused(it))
        }
        val input = previewInput(post, product, text)
        val drawn = post.template?.let { images.drawnImage(product.id, it.id, it.version, post.language) }
        return Outcome.Ok(
            Preview(
                post = post,
                product = product,
                text = text,
                platforms = PreviewRules.platforms(input),
                warnings = PreviewRules.warnings(input),
                ruleProblems = input.ruleProblems,
                image = drawn?.let { d -> imagesDir?.resolve(d.fileName)?.takeIf { it.toFile().isFile } },
                lastCheckedAt = product.lastCheckedAt,
                failedLoads = product.counters.failedLoads,
                notFoundLoads = product.counters.notFoundLoads,
                destinations = destinationsFor(post.language),
                languages = posts.forProduct(product.id).groupBy { it.language }.mapValues { (_, l) -> l.maxBy { it.id }.state },
                events = posts.events(post.id),
            ),
        )
    }

    fun approve(id: Long, person: Person): Outcome<ReadyPost, ReadyError> {
        val (post, product, text) = load(id) ?: return Outcome.Err(ReadyError.NotFound)
        TeamPermissions.check(person, Action.APPROVE, overrides(), target(post, product, text), settings().noSelfApproval)?.let {
            return Outcome.Err(ReadyError.Refused(it))
        }
        val notNow = when {
            post.state != ReadyPostState.WAITING -> ReadyError.AlreadyDecided(post.state)
            !postable(product) -> ReadyError.ProductNotPostable
            else -> null
        }
        if (notNow != null) return Outcome.Err(notNow)
        val warnings = PreviewRules.warnings(previewInput(post, product, text))
        if (PreviewRules.blocksApproval(warnings)) return Outcome.Err(ReadyError.Blocked(warnings.filter { it.blocks }))
        return result(posts.approve(id, hashNow(post, product), person.id))
    }

    fun reject(id: Long, person: Person, note: RejectNote): Outcome<ReadyPost, ReadyError> {
        val (post, product, text) = load(id) ?: return Outcome.Err(ReadyError.NotFound)
        TeamPermissions.check(person, Action.REJECT, overrides(), target(post, product, text))?.let {
            return Outcome.Err(ReadyError.Refused(it))
        }
        return result(posts.reject(id, note, person.id))
    }

    /**
     * New words. Whoever may reject gets them now: the post is rejected with the reason and the writer is asked once.
     * Someone who may only ask (staff, by default) leaves a request that the queue shows.
     */
    suspend fun redraft(id: Long, person: Person, note: RejectNote): Outcome<Unit, ReadyError> {
        if (!note.reason.blamesWords) return Outcome.Err(ReadyError.RedraftNeedsWordsReason)
        val (post, product, text) = load(id) ?: return Outcome.Err(ReadyError.NotFound)
        val target = target(post, product, text)
        if (TeamPermissions.check(person, Action.REJECT, overrides(), target) == null) {
            val rejected = result(posts.reject(id, note, person.id))
            if (rejected is Outcome.Err) return rejected
            return when (val drafted = postTexts.draft(product.id, post.language, person.id)) {
                is Outcome.Err -> Outcome.Err(ReadyError.Words(drafted.error))
                is Outcome.Ok -> Outcome.Ok(Unit).also { refresh(person.id) }
            }
        }
        TeamPermissions.check(person, Action.REQUEST_REDRAFT, overrides(), target)?.let { return Outcome.Err(ReadyError.Refused(it)) }
        return if (posts.requestRedraft(id, note, person.id)) Outcome.Ok(Unit) else Outcome.Err(ReadyError.AlreadyDecided(post.state))
    }

    /**
     * A person's own words for the post. They are checked like any draft and need approval like any draft; the old post
     * goes stale and its decision event keeps the AI text and the new text side by side.
     */
    fun edit(id: Long, person: Person, newText: String, backTranslation: String): Outcome<ReadyPost, ReadyError> {
        val (post, product, text) = load(id) ?: return Outcome.Err(ReadyError.NotFound)
        val refused = TeamPermissions.check(person, Action.EDIT, overrides(), target(post, product, text))
        if (refused != null) return Outcome.Err(ReadyError.Refused(refused))
        if (post.state == ReadyPostState.STALE) return Outcome.Err(ReadyError.AlreadyDecided(post.state))
        // The new words, the edit event with both texts and the new post: one transaction (decision events, Sprint 8).
        return posts.atomically {
            when (val r = postTexts.editByHand(product.id, post.language, newText, backTranslation, person.id)) {
                is Outcome.Err -> Outcome.Err(ReadyError.Words(r.error))
                is Outcome.Ok -> {
                    posts.recordEdit(post.id, aiText = text.text, finalText = r.value.text, actor = person.id)
                    // The words were just saved as a draft, so they freeze; anything else is a bug and rolls it all back.
                    Outcome.Ok(checkNotNull(freezeNow(checkNotNull(products.product(product.id)), post.language, person.id)))
                }
            }
        }
    }

    /**
     * Approves every waiting post of one product, of one language, or of one product in one language (at least one is
     * given). Each post is checked on its own, as if pressed one by one.
     */
    fun approveBatch(productId: Long?, language: String?, person: Person): Map<Long, Outcome<ReadyPost, ReadyError>> {
        require(productId != null || language != null) { "a batch is by product, by language or both" }
        return posts.waiting().filter { (productId == null || it.productId == productId) && (language == null || it.language == language) }
            .associate { it.id to approve(it.id, person) }
    }

    // ---- inside

    private fun freezeNow(product: CatalogProduct, language: String, actor: String): ReadyPost? {
        val text = texts.current(product.id, language)?.takeIf { it.state == PostTextState.DRAFT || it.state == PostTextState.APPROVED }
            ?: return null
        val template = currentTemplate()
        val hash = ReadyPostStates.contentHash(text.id, text.text, language, template, product.contentHash)
        return posts.freeze(NewReadyPost(product.id, language, text.id, template, hash), actor)
    }

    private fun currentTemplate(): TemplateRef? = settings().defaultTemplateId.takeIf { it.isNotBlank() }
        ?.let { images.latestTemplate(it) }
        ?.let { TemplateRef(it.id, it.version, it.layoutHash) }

    /** The hash the post would have if frozen now: its words, the current template and the product as it is now. */
    private fun hashNow(post: ReadyPost, product: CatalogProduct): String {
        val current = texts.current(product.id, post.language)
        val text = current?.takeIf { it.id == post.postTextId } ?: return "changed"
        return ReadyPostStates.contentHash(text.id, text.text, post.language, currentTemplate(), product.contentHash)
    }

    private fun load(id: Long): Triple<ReadyPost, CatalogProduct, PostText>? {
        val post = posts.byId(id) ?: return null
        val product = products.product(post.productId) ?: return null
        val text = texts.byId(post.postTextId) ?: return null
        return Triple(post, product, text)
    }

    private fun target(post: ReadyPost, product: CatalogProduct, text: PostText) =
        TeamPermissions.Target(post.language, product.productType, text.writer)

    private fun previewInput(post: ReadyPost, product: CatalogProduct, text: PostText): PreviewInput {
        val need = postTexts.needs()[post.language]
        val glossary = texts.glossary(post.language)
        val context = DraftContext(
            linksAllowed = need?.linksAllowed ?: false,
            avoidWords = glossary[GlossaryKind.AVOID].orEmpty(),
            protectedTerms = listOf(product.title) + glossary[GlossaryKind.KEEP].orEmpty(),
            language = post.language,
        )
        val drawn = post.template?.let { images.drawnImage(product.id, it.id, it.version, post.language) }
        val layout = post.template?.let { images.template(it.id, it.version) }?.layout
        val imageValues = buildMap {
            put("title", product.title)
            put("description", product.description)
        }
        return PreviewInput(
            text = text.text,
            language = post.language,
            filled = filledValues(product),
            hasImage = post.template != null,
            imageLanguage = drawn?.language,
            linksAllowed = need?.linksAllowed ?: false,
            ruleProblems = DraftCheck.check(text.text, text.backTranslation, context),
            checksFailing = product.state != ProductState.ACTIVE || product.counters.failedLoads > 0,
            captionLimit = captionLimit(),
            templateHasLanguage = layout == null || TemplateWords.hasLanguage(layout, post.language),
            imageShowsLink = layout != null && TemplateWords.showsLink(layout, post.language, imageValues) == true,
        )
    }

    /** What the send step would fill in now, for the preview only. Prices are shown in US dollars. */
    private fun filledValues(product: CatalogProduct): Map<String, String> {
        val s = settings()
        return buildMap {
            product.price?.takeIf(PriceRules::canShow)?.let { put("price", PriceText.show(it)) }
            put("link", s.orderLinks)
            put("support", s.supportLink)
            put("stock", if (product.inStock) "In stock" else "Out of stock")
        }
    }

    /** The groups a preview lists, per language: read again at most every few seconds (it reads every group). */
    private fun destinationsFor(language: String): List<DestinationRules> {
        val now = System.nanoTime()
        val cached = groupsCache?.takeIf { now - it.first < GROUPS_TTL_NANOS }?.second
        val byLanguage = cached ?: destinations.batch { readGroups() }.also { groupsCache = now to it }
        return byLanguage[language].orEmpty()
    }

    @Volatile private var groupsCache: Pair<Long, Map<String, List<DestinationRules>>>? = null

    private fun readGroups(): Map<String, List<DestinationRules>> = destinations.list()
        .filter { it.permission is PermissionState.Valid && it.pause == null }
        .mapNotNull { d ->
            val language = texts.language(d.id)?.language ?: return@mapNotNull null
            destinations.rules(d.id)?.effective?.let { language to DestinationRules(d.title, it) }
        }
        .groupBy({ it.first }, { it.second })

    private fun result(decision: ReadyDecision): Outcome<ReadyPost, ReadyError> = when (decision) {
        is ReadyDecision.Done -> Outcome.Ok(decision.post)
        ReadyDecision.NotFound -> Outcome.Err(ReadyError.NotFound)
        is ReadyDecision.AlreadyDecided -> Outcome.Err(ReadyError.AlreadyDecided(decision.state))
        ReadyDecision.OutOfDate -> Outcome.Err(ReadyError.OutOfDate)
    }

    private companion object {
        val LIVE = setOf(ReadyPostState.WAITING, ReadyPostState.APPROVED)
        const val GROUPS_TTL_NANOS = 5_000_000_000L
    }
}
