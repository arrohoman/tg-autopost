package autopost.core.domain

import autopost.core.domain.kit.PriceRules
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProductHashesTest {
    private val usd = Money(499, "USD")

    @Test
    fun `a hash is 64 hex characters and always the same for the same words`() {
        val h = ProductHashes.content("Coins", "500 coins", "https://x/i.png")
        assertTrue(Regex("[0-9a-f]{64}").matches(h))
        assertEquals(h, ProductHashes.content("Coins", "500 coins", "https://x/i.png"))
        // Known answers worked out outside Kotlin (Python's hashlib). A change to the recipe would retire every post text.
        assertEquals("b7b492ee0de3858b8bd8da2180c13eb04063eb2bc589a9bb3ac4a34aa843e295", h)
        assertEquals("304dd7f5de6791acb4814d2863cc49b977c65aaefe855b533905372388026e19", ProductHashes.offer(usd, true))
    }

    @Test
    fun `spacing and unicode form do not change the content hash`() {
        val a = ProductHashes.content("  Game   Coins ", "caf\u00e9\n pack", "https://x/i.png")
        val b = ProductHashes.content("Game Coins", "cafe\u0301 pack", "https://x/i.png")
        assertEquals(a, b)
    }

    @Test
    fun `title, description and image each change the content hash`() {
        val base = ProductHashes.content("Coins", "500", "i")
        assertNotEquals(base, ProductHashes.content("Coins!", "500", "i"))
        assertNotEquals(base, ProductHashes.content("Coins", "501", "i"))
        assertNotEquals(base, ProductHashes.content("Coins", "500", "j"))
    }

    @Test
    fun `parts cannot be shifted from one field to the next`() {
        assertNotEquals(ProductHashes.content("ab", "c", ""), ProductHashes.content("a", "bc", ""))
    }

    @Test
    fun `price and stock never change the content hash, only the offer hash`() {
        val a = ProductListing("p", "Coins", "d", "i", "l", usd, true)
        val b = a.copy(price = Money(999, "USD"), inStock = false, link = "other")
        assertEquals(ProductHashes.content(a), ProductHashes.content(b))
        assertNotEquals(ProductHashes.offer(a), ProductHashes.offer(b))
    }

    @Test
    fun `the offer hash sees price, currency and stock`() {
        val base = ProductHashes.offer(usd, true)
        assertNotEquals(base, ProductHashes.offer(Money(500, "USD"), true))
        assertNotEquals(base, ProductHashes.offer(Money(499, "EUR"), true))
        assertNotEquals(base, ProductHashes.offer(usd, false))
        assertNotEquals(base, ProductHashes.offer(null, true))
        assertEquals(base, ProductHashes.offer(Money(499, "USD"), true))
    }

    @Test
    fun `the two hashes of the same product differ`() {
        assertNotEquals(ProductHashes.content("a", "b", "c"), ProductHashes.offer(usd, true))
    }

    // ---- money

    @Test
    fun `Money refuses nonsense and orNull never throws`() {
        assertFailsWith<IllegalArgumentException> { Money(-1, "USD") }
        assertFailsWith<IllegalArgumentException> { Money(1, "usd") }
        assertFailsWith<IllegalArgumentException> { Money(Money.MAX_MINOR + 1, "USD") }
        assertNull(Money.orNull(null, "USD"))
        assertNull(Money.orNull(100, null))
        assertNull(Money.orNull(100, "US"))
        assertNull(Money.orNull(-5, "USD"))
        assertEquals(Money(100, "USD"), Money.orNull(100, " usd "))
    }

    // ---- price jump

    @Test
    fun `a change of 30 percent or more holds, either way`() {
        assertFalse(PriceRules.holds(Money(1000, "USD"), Money(1299, "USD")))
        assertTrue(PriceRules.holds(Money(1000, "USD"), Money(1300, "USD")))
        assertFalse(PriceRules.holds(Money(1000, "USD"), Money(701, "USD")))
        assertTrue(PriceRules.holds(Money(1000, "USD"), Money(700, "USD")))
        assertTrue(PriceRules.holds(Money(1000, "USD"), Money(10, "USD")))
    }

    @Test
    fun `small changes and the same price never hold`() {
        assertFalse(PriceRules.holds(Money(1000, "USD"), Money(1000, "USD")))
        assertFalse(PriceRules.holds(Money(1000, "USD"), Money(1100, "USD")))
        assertFalse(PriceRules.holds(Money(1000, "USD"), Money(900, "USD")))
    }

    @Test
    fun `another currency holds, a missing price never does`() {
        assertTrue(PriceRules.holds(Money(1000, "USD"), Money(1000, "EUR")))
        assertFalse(PriceRules.holds(null, Money(1000, "USD")))
        assertFalse(PriceRules.holds(Money(1000, "USD"), null))
    }

    @Test
    fun `a change from zero holds and the threshold can be changed`() {
        assertTrue(PriceRules.holds(Money(0, "USD"), Money(1, "USD")))
        assertTrue(PriceRules.holds(Money(1000, "USD"), Money(1200, "USD"), percent = 10))
        assertFalse(PriceRules.holds(Money(1000, "USD"), Money(1200, "USD"), percent = 50))
    }

    @Test
    fun `the largest allowed price does not overflow`() {
        assertTrue(PriceRules.holds(Money(1, "USD"), Money(Money.MAX_MINOR, "USD")))
        assertFalse(PriceRules.holds(Money(Money.MAX_MINOR, "USD"), Money(Money.MAX_MINOR, "USD")))
        assertTrue(PriceRules.holds(Money(Money.MAX_MINOR, "USD"), Money(1, "USD")))
    }

    // ---- failed-check alerts

    private val t0 = Instant.parse("2026-12-18T10:00:00Z")

    @Test
    fun `an alert is due after 24 hours without a good load, and then once a day`() {
        assertFalse(FailedCheckAlerts.isDue(t0, t0, null, t0.plus(Duration.ofHours(23))))
        assertTrue(FailedCheckAlerts.isDue(t0, t0, null, t0.plus(Duration.ofHours(24))))
        val alerted = t0.plus(Duration.ofHours(24))
        assertFalse(FailedCheckAlerts.isDue(t0, t0, alerted, alerted.plus(Duration.ofHours(23))))
        assertTrue(FailedCheckAlerts.isDue(t0, t0, alerted, alerted.plus(Duration.ofHours(24))))
    }

    @Test
    fun `a product never loaded counts from when it was added`() {
        assertTrue(FailedCheckAlerts.isDue(null, t0, null, t0.plus(Duration.ofHours(25))))
        assertFalse(FailedCheckAlerts.isDue(null, t0, null, t0.plus(Duration.ofHours(1))))
    }
}
