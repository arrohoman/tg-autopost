package autopost.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PriceTextTest {
    @Test
    fun `prices become minor units with their currency`() {
        mapOf(
            "4.99 USD" to Money(499, "USD"),
            "\$4.99" to Money(499, "USD"),
            "\$1,299.50" to Money(129950, "USD"),
            "12,50 €" to Money(1250, "EUR"),
            "1.299,50 EUR" to Money(129950, "EUR"),
            "USD 25" to Money(2500, "USD"),
            "৳ 450" to Money(45000, "BDT"),
            "1,299 USD" to Money(129900, "USD"),
            "0.29 GBP" to Money(29, "GBP"),
            "1\u00a0299,50 EUR" to Money(129950, "EUR"),
        ).forEach { (text, expected) -> assertEquals(expected, PriceText.parse(text), text) }
    }

    @Test
    fun `a price without a currency is not a price unless a default is given`() {
        assertNull(PriceText.parse("4.99"))
        assertEquals(Money(499, "USD"), PriceText.parse("4.99", "USD"))
        assertEquals(Money(499, "EUR"), PriceText.parse("4.99 EUR", "USD"))
    }

    @Test
    fun `text with no number, or an absurd one, is not a price`() {
        assertNull(PriceText.parse("free USD"))
        assertNull(PriceText.parse(""))
        assertNull(PriceText.parse("99999999999999999999999 USD"))
    }

    @Test
    fun `the price is the number next to the currency, not a pack size`() {
        assertEquals(Money(499, "USD"), PriceText.parse("500 Diamonds - \$4.99"))
        assertEquals(Money(99, "USD"), PriceText.parse("PUBG 60 UC for 0.99 USD"))
        assertEquals(Money(350, "EUR"), PriceText.parse("Top up 500 coins, only €3,50!"))
        assertEquals(Money(499, "USD"), PriceText.parse("\$4.99 (was \$4.99)"))
    }

    @Test
    fun `a price never runs into the numbers after it`() {
        // The second Opus review found these read as $1,299.50, $499.10, $12,992.00 and $5.00.
        assertEquals(Money(1299, "USD"), PriceText.parse("\$12.99, 500 coins"))
        assertEquals(Money(499, "USD"), PriceText.parse("\$4.99, 100 bonus"))
        assertEquals(Money(1299, "USD"), PriceText.parse("\$12.99 2 left"))
        assertEquals(Money(499, "USD"), PriceText.parse("USD 4.99 500"))
        assertEquals(Money(500, "USD"), PriceText.parse("\$5.00 \$5"))
        assertEquals(Money(500, "USD"), PriceText.parse("\$5 100 bonus"))
        assertNull(PriceText.parse("1,2345 USD"))
    }

    @Test
    fun `unclear text is no price rather than a wrong one`() {
        listOf("NEW 60 UC 5", "C\$ 12.99", "1.299 KWD", "\$4.99 or \$5.99", "60 UC and 500 coins", "Buy 2 get 1 free").forEach {
            assertNull(PriceText.parse(it, "USD"), it)
        }
    }

    @Test
    fun `it agrees with the Python helper on the shared examples`() {
        // Same table as helper-python/tests/test_prices.py, so both sides read one price the same way.
        assertEquals(129950L, PriceText.parse("\$1,299.50")?.minor)
        assertEquals(1250L, PriceText.parse("12,50 €")?.minor)
        assertEquals(129900L, PriceText.parse("1,299", "USD")?.minor)
        assertEquals(5L, PriceText.parse("Price: 0.05 GBP")?.minor)
    }
}
