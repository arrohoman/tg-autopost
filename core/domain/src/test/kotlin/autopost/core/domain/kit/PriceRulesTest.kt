package autopost.core.domain.kit

import autopost.core.domain.Money
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PriceRulesTest {
    private val now = Instant.parse("2026-12-18T10:00:00Z")
    private fun usd(minor: Long) = Money(minor, "USD")
    private fun daysAgo(days: Long, minor: Long) = PriceRules.PricePoint(now.minus(Duration.ofDays(days)), usd(minor))

    @Test
    fun `post text with a typed price is found, in any script, placeholders and pack sizes are not`() {
        listOf(
            "Only $4.99 today", "Now 12.99 USD!", "now 12.99 usd", "€12,50", "৳৫০০ only", "₹५०० में", "Rs 500", "Rs. 500", "Tk 500",
            "500 টাকা", "۵۰۰ روپے", "12.99 dollars", "100 rupees",
        ).forEach { assertTrue(PriceRules.typedPrices(it).isNotEmpty(), it) }
        listOf(
            "Only {price} today, {stock} left",
            "500 coins delivered in 5 minutes",
            "Get 500 coins",
            "Top 10 packs",
            "Level 99 gear",
            "Buy now for 3 friends",
            "Try 3 packs",
            "pen 2 notes",
        ).forEach { assertTrue(PriceRules.typedPrices(it).isEmpty(), it) }
    }

    @Test
    fun `a was price is honest only above the offer and equal to the lowest price of the 30 days before the offer`() {
        val offerStart = now.minus(Duration.ofDays(2))
        val history = listOf(daysAgo(40, 500), daysAgo(20, 1000), daysAgo(5, 1200), daysAgo(1, 800)) // the offer itself is 800
        assertTrue(PriceRules.isHonestWasPrice(usd(1000), usd(800), offerStart, history))
        assertFalse(PriceRules.isHonestWasPrice(usd(1200), usd(800), offerStart, history)) // higher than the 30-day low
        assertFalse(PriceRules.isHonestWasPrice(usd(500), usd(400), offerStart, history)) // that low was 40 days before
        assertFalse(PriceRules.isHonestWasPrice(usd(800), usd(800), offerStart, history)) // "was $8, now $8"
        assertFalse(PriceRules.isHonestWasPrice(usd(1000), usd(1100), offerStart, history)) // not a discount
        assertFalse(PriceRules.isHonestWasPrice(Money(1000, "EUR"), Money(800, "EUR"), offerStart, history))
        assertFalse(PriceRules.isHonestWasPrice(usd(1000), usd(800), offerStart, emptyList()))
    }

    @Test
    fun `the price-jump hold lives here`() {
        assertTrue(PriceRules.holds(usd(1000), usd(1300)))
        assertTrue(PriceRules.holds(usd(1000), usd(700)))
        assertFalse(PriceRules.holds(usd(1000), usd(1299)))
    }
}
