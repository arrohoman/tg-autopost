package autopost.core.domain

import java.security.MessageDigest
import java.text.Normalizer
import java.time.Duration
import java.time.Instant

/**
 * SHA-256 of what a product says. The two hashes answer different questions:
 *
 * - content hash: title, description and image. A change retires post texts and asks for new approval (Sprints 7, 8).
 * - offer hash: price, currency and whether it is in stock. A change only adds a history row; it never re-opens
 *   approval, because price and stock are filled at send time (CLAUDE.md coding conventions).
 *
 * The link is in neither: it is a placeholder filled when the post is sent.
 */
object ProductHashes {
    fun content(title: String, description: String, imageUrl: String): String =
        sha256("content-v1", clean(title), clean(description), imageUrl.trim())

    fun offer(price: Money?, inStock: Boolean): String =
        sha256("offer-v1", price?.minor?.toString().orEmpty(), price?.currency.orEmpty(), if (inStock) "in" else "out")

    fun content(listing: ProductListing): String = content(listing.title, listing.description, listing.imageUrl)

    fun offer(listing: ProductListing): String = offer(listing.price, listing.inStock)

    private fun clean(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC).trim().replace(Regex("\\s+"), " ")

    /** Each part is length-prefixed, so ("ab", "c") and ("a", "bc") never collide. */
    private fun sha256(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach { part ->
            val bytes = part.toByteArray(Charsets.UTF_8)
            digest.update("${bytes.size}:".toByteArray(Charsets.UTF_8))
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** A new price far above the last confirmed one waits for one confirmation from a person (PLAN.md Sprint 5). */
object PriceJump {
    /** Only a rise holds. A new price in another currency also holds. A missing price on either side never does. */
    fun holds(confirmed: Money?, seen: Money?, percent: Int = Defaults.PRICE_JUMP_PERCENT): Boolean {
        if (confirmed == null || seen == null) return false
        if (confirmed.currency != seen.currency) return true
        return seen.minor * PERCENT_BASE > confirmed.minor * (PERCENT_BASE + percent)
    }

    private const val PERCENT_BASE = 100L
}

/** Alerts for products whose checks keep failing: once a day after 24 hours without a good load. */
object FailedCheckAlerts {
    val AFTER: Duration = Duration.ofHours(24)

    /** [lastGoodLoad] is null for a product never loaded since it was added; then [added] counts. */
    fun isDue(lastGoodLoad: Instant?, added: Instant, lastAlert: Instant?, now: Instant): Boolean {
        val since = lastGoodLoad ?: added
        val failingLongEnough = Duration.between(since, now) >= AFTER
        val alertedToday = lastAlert != null && Duration.between(lastAlert, now) < AFTER
        return failingLongEnough && !alertedToday
    }
}
