package autopost.core.domain.kit

import autopost.core.domain.Money
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PriceRulesTest {
    private val now = Instant.parse("2026-12-18T10:00:00Z")
    private fun usd(minor: Long) = Money(minor, "USD")
    private fun daysAgo(days: Long, minor: Long) = PriceRules.PricePoint(now.minus(Duration.ofDays(days)), usd(minor))

    @Test
    fun `post text with a typed price is found, placeholders and pack sizes are not`() {
        assertEquals(listOf("$4"), PriceRules.typedPrices("Only $4.99 today"))
        assertEquals(listOf("9 USD"), PriceRules.typedPrices("Now 12.99 USD!"))
        assertEquals(listOf("€1"), PriceRules.typedPrices("€12,50"))
        assertTrue(PriceRules.typedPrices("Only {price} today, {stock} left").isEmpty())
        assertTrue(PriceRules.typedPrices("500 coins delivered in 5 minutes").isEmpty())
    }

    @Test
    fun `a was price is honest only when it is the lowest real price of the last 30 days`() {
        val history = listOf(daysAgo(40, 500), daysAgo(20, 1000), daysAgo(5, 1200))
        assertTrue(PriceRules.isHonestWasPrice(usd(1000), history, now))
        assertFalse(PriceRules.isHonestWasPrice(usd(1200), history, now)) // higher than the 30-day low
        assertFalse(PriceRules.isHonestWasPrice(usd(500), history, now)) // that low was 40 days ago
        assertFalse(PriceRules.isHonestWasPrice(Money(1000, "EUR"), history, now))
        assertFalse(PriceRules.isHonestWasPrice(usd(1000), emptyList(), now))
    }

    @Test
    fun `the price-jump hold lives here`() {
        assertTrue(PriceRules.holds(usd(1000), usd(1300)))
        assertTrue(PriceRules.holds(usd(1000), usd(700)))
        assertFalse(PriceRules.holds(usd(1000), usd(1299)))
    }
}
