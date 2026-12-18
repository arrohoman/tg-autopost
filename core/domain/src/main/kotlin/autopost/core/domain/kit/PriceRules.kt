package autopost.core.domain.kit

import autopost.core.domain.Defaults
import autopost.core.domain.Money
import java.time.Duration
import java.time.Instant

/**
 * The one home for price checks (CLAUDE.md, core/domain/kit): the price-jump hold, the "no typed prices" check on post
 * text, and the honest "was" price. Guardrail 14: posts state the real price and make no false claims.
 */
object PriceRules {
    /** A "was" price must be the lowest real price in this many days before the offer. */
    val WAS_PRICE_WINDOW: Duration = Duration.ofDays(30)

    private const val PERCENT_BASE = 100L

    /**
     * Does a newly seen price wait for a person before it is used? A change of [percent] or more either way (default
     * from Settings, 30%), or a change of currency, holds the product's posts until a person confirms the new price.
     * The same price never holds, and a missing price on either side never does.
     */
    fun holds(confirmed: Money?, seen: Money?, percent: Int = Defaults.PRICE_JUMP_PERCENT): Boolean {
        if (confirmed == null || seen == null || confirmed == seen) return false
        if (confirmed.currency != seen.currency) return true
        val change = kotlin.math.abs(seen.minor - confirmed.minor)
        return change * PERCENT_BASE >= confirmed.minor * percent
    }

    private const val CURRENCY = "(?:[$€£₹৳₨]|(?<![A-Za-z])[A-Z]{3}(?![A-Za-z]))"
    private const val GAP = "[ \\u00a0\\u202f]?"
    private val currencyNextToDigit = Regex("$CURRENCY$GAP[0-9]|[0-9]$GAP$CURRENCY")

    /**
     * Post text never carries a typed price: prices are the `{price}` placeholder, filled at send time (CLAUDE.md
     * coding conventions). Returns the typed prices found, so a validator can refuse the text and say where.
     */
    fun typedPrices(text: String): List<String> = currencyNextToDigit.findAll(text).map { it.value }.toList()

    /** One price a product really had, from its history. */
    data class PricePoint(val at: Instant, val price: Money)

    /**
     * A "was" price is honest only if it equals the lowest real price in the [WAS_PRICE_WINDOW] before [now], in the
     * same currency. No history in the window means no "was" price may be shown.
     */
    fun isHonestWasPrice(was: Money, history: List<PricePoint>, now: Instant): Boolean {
        val from = now.minus(WAS_PRICE_WINDOW)
        val lowest = history.filter { !it.at.isBefore(from) && !it.at.isAfter(now) && it.price.currency == was.currency }
            .minOfOrNull { it.price.minor } ?: return false
        return was.minor == lowest
    }
}
