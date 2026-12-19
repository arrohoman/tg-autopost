package autopost.scheduler

import autopost.core.data.CatalogProduct
import autopost.core.data.DestinationView
import autopost.core.data.Post
import autopost.core.data.PostText
import autopost.core.data.ProductRepository
import autopost.core.data.ReadyPost
import autopost.core.domain.AppSettings
import autopost.core.domain.DraftCheck
import autopost.core.domain.FillDecision
import autopost.core.domain.FillRules
import autopost.core.domain.HoldReason
import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.PostState
import autopost.core.domain.PreviewRules
import autopost.core.domain.PriceText
import autopost.core.domain.ProductFacts
import autopost.core.domain.ReadyPostStates
import autopost.pipeline.ImageService
import autopost.pipeline.TemplateWords
import java.nio.file.Path

/** What the fill step made of a post: the exact words and image to send, or where the post ends instead. */
internal sealed interface Filled {
    data class Ready(val text: String, val image: Path?) : Filled

    data class End(val state: PostState, val reason: String) : Filled
}

/**
 * Fills a post at send time (PLAN.md Sprint 10) and checks it once more, as the Sprint 8 review asked: the words and the
 * product still match what was approved, the price is the current one in US dollars (the last known one while checks
 * fail), the image is drawn from the approved template version and shows a link only where links are allowed, and the
 * caption fits with the real price.
 */
internal class Filler(
    private val stores: SchedulerStores,
    private val images: ImageService?,
    private val settings: () -> AppSettings,
    private val captionLimit: () -> Int,
) {
    suspend fun fill(p: Post, ready: ReadyPost, destination: DestinationView): Filled {
        val product = stores.products.product(p.productId) ?: return Filled.End(PostState.CANCELLED, "the product is gone")
        val text = approvedWords(ready, product) ?: return hold(HoldReason.WORDS_CHANGED)
        return when (val d = FillRules.decide(facts(stores.products, product))) {
            FillDecision.Cancel -> Filled.End(PostState.CANCELLED, "the product was delisted or archived")
            FillDecision.Skip -> Filled.End(PostState.SKIPPED, "sold out or paused")
            is FillDecision.Hold -> hold(d.reason)
            is FillDecision.Fill -> fillWith(d.price, text, ready, product, destination)
        }
    }

    /** The words, only if they and the product are still exactly what was approved. */
    private fun approvedWords(ready: ReadyPost, product: CatalogProduct): PostText? {
        val text = stores.texts.byId(ready.postTextId) ?: return null
        val hashNow = ReadyPostStates.contentHash(text.id, text.text, ready.language, ready.template, product.contentHash)
        return text.takeIf { hashNow == ready.contentHash }
    }

    private suspend fun fillWith(
        price: Money?,
        text: PostText,
        ready: ReadyPost,
        product: CatalogProduct,
        destination: DestinationView,
    ): Filled {
        // Words with a link go only where the destination's rules allow links now, whatever they allowed at approval.
        val linksAllowed = stores.destinations.rules(destination.id)?.effective?.linksAllowed == true
        if (usesLink(text.text) && !linksAllowed) return hold(HoldReason.LINK_NOT_ALLOWED)
        // Telegram trims the words it keeps, so they are trimmed here too: what is saved, sent and looked for in the chat match.
        val shown = shownWords(price, text, product)?.trim() ?: return hold(HoldReason.LINK_NOT_SET)
        val image = when (val i = image(ready, product, destination)) {
            is ImageStep.Hold -> return hold(i.reason)
            is ImageStep.File -> i.path
            ImageStep.None -> null
        }
        val limit = if (image != null) captionLimit() else PreviewRules.TELEGRAM_MESSAGE_LIMIT
        return if (shown.length > limit) hold(HoldReason.TOO_LONG) else Filled.Ready(shown, image)
    }

    /** The words with price, links and stock filled in; null when they use a link Settings does not have. */
    private fun shownWords(price: Money?, text: PostText, product: CatalogProduct): String? {
        val s = settings()
        val values = buildMap {
            price?.let { put("price", PriceText.show(it)) }
            put("link", s.orderLinks)
            put("support", s.supportLink)
            put("stock", if (product.inStock) "In stock" else "Out of stock")
        }
        if (LINK_WORDS.findAll(text.text).any { values[it.groupValues[1]].isNullOrBlank() }) return null
        return PreviewRules.fill(text.text, values)
    }

    private sealed interface ImageStep {
        data object None : ImageStep

        data class File(val path: Path) : ImageStep

        data class Hold(val reason: HoldReason) : ImageStep
    }

    private suspend fun image(ready: ReadyPost, product: CatalogProduct, destination: DestinationView): ImageStep {
        val t = ready.template ?: return ImageStep.None
        val layout = stores.images.template(t.id, t.version)?.layout ?: return ImageStep.Hold(HoldReason.NO_IMAGE)
        val linksAllowed = stores.destinations.rules(destination.id)?.effective?.linksAllowed == true
        // An image that shows a link or an @name (or one that cannot be read) goes only where links are allowed.
        if (TemplateWords.showsLink(layout, ready.language, imageValues(product)) != false && !linksAllowed) {
            return ImageStep.Hold(HoldReason.IMAGE_SHOWS_LINK)
        }
        val drawn = images?.imageForVersion(product, t, ready.language) as? Outcome.Ok
        return drawn?.value?.file?.let { ImageStep.File(it) } ?: ImageStep.Hold(HoldReason.NO_IMAGE)
    }

    private fun hold(reason: HoldReason) = Filled.End(PostState.HELD, reason.name)

    companion object {
        private val LINK_WORDS = Regex("""\{(link|support)\}""")

        /** Words that use {link} or {support}, or show a typed link or @name. */
        fun usesLink(words: String): Boolean =
            LINK_WORDS.containsMatchIn(words) || DraftCheck.typedLinks(words.replace(ANY_WORD, " ")).isNotEmpty()

        /** What the fill step and the planner need to know about a product now (Sprint 5's conditions included). */
        fun facts(products: ProductRepository, product: CatalogProduct) = ProductFacts(
            state = product.state,
            inStock = product.inStock,
            paused = products.postingPaused(product.id),
            price = product.price,
            priceHeld = product.priceHeld,
            leftSource = !products.inLastGoodLoad(product.id),
        )

        private val ANY_WORD = Regex("""\{[a-z_]+\}""")

        fun imageValues(product: CatalogProduct): Map<String, String> =
            mapOf("title" to product.title, "description" to product.description)
    }
}
