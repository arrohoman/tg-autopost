package autopost.core.domain

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProductTransitionsTest {
    private fun listing(inStock: Boolean = true, price: Money? = Money(499, "USD")) =
        ProductListing("p1", "Coins", "500 coins", "https://x/i.png", "https://x/p", price, inStock)

    private val inStock = CheckResult.Loaded(listing(true))
    private val outOfStock = CheckResult.Loaded(listing(false))
    private val failed = CheckResult.LoadFailed("HTTP 503")
    private val gone = CheckResult.NotFound

    private fun track(state: ProductState, counters: CheckCounters = CheckCounters()) = ProductTrack(state, counters)

    private fun run(start: ProductTrack, vararg results: CheckResult): ProductTrack = results.fold(start) { t, r ->
        ProductTransitions.next(t, r)
    }

    // ---- one test per row of the table

    @Test
    fun `ACTIVE to SOLD_OUT happens at once`(): Unit =
        assertEquals(ProductState.SOLD_OUT, run(track(ProductState.ACTIVE), outOfStock).state)

    @Test
    fun `ACTIVE to UNKNOWN after 3 failed loads`(): Unit =
        assertEquals(ProductState.UNKNOWN, run(track(ProductState.ACTIVE), failed, failed, failed).state)

    @Test
    fun `ACTIVE to DELISTED after 3 loads not found`(): Unit =
        assertEquals(ProductState.DELISTED, run(track(ProductState.ACTIVE), gone, gone, gone).state)

    @Test
    fun `ACTIVE to ARCHIVED by a person`(): Unit = assertEquals(ProductState.ARCHIVED, ProductTransitions.archive().state)

    @Test
    fun `SOLD_OUT to ACTIVE after 2 in-stock loads`(): Unit =
        assertEquals(ProductState.ACTIVE, run(track(ProductState.SOLD_OUT), inStock, inStock).state)

    @Test
    fun `SOLD_OUT to UNKNOWN after 3 failed loads`(): Unit =
        assertEquals(ProductState.UNKNOWN, run(track(ProductState.SOLD_OUT), failed, failed, failed).state)

    @Test
    fun `SOLD_OUT to DELISTED after 3 loads not found`(): Unit =
        assertEquals(ProductState.DELISTED, run(track(ProductState.SOLD_OUT), gone, gone, gone).state)

    @Test
    fun `UNKNOWN to ACTIVE when a load shows it in stock`(): Unit =
        assertEquals(ProductState.ACTIVE, run(track(ProductState.UNKNOWN), inStock).state)

    @Test
    fun `UNKNOWN to SOLD_OUT when a load shows it out of stock`(): Unit =
        assertEquals(ProductState.SOLD_OUT, run(track(ProductState.UNKNOWN), outOfStock).state)

    @Test
    fun `UNKNOWN to DELISTED after 3 loads not found`(): Unit =
        assertEquals(ProductState.DELISTED, run(track(ProductState.UNKNOWN), gone, gone, gone).state)

    @Test
    fun `DELISTED to SOLD_OUT when it loads again, and ACTIVE only after one more in-stock load`() {
        val back = run(track(ProductState.DELISTED), inStock)
        assertEquals(ProductState.SOLD_OUT, back.state)
        assertEquals(ProductState.ACTIVE, run(back, inStock).state)
    }

    @Test
    fun `ARCHIVED to UNKNOWN by a person`(): Unit =
        assertEquals(ProductState.UNKNOWN, ProductTransitions.unarchive(track(ProductState.ARCHIVED)).state)

    @Test
    fun `every allowed transition is covered above and nothing else is allowed`() {
        assertEquals(15, ProductTransitions.allowed.size)
        assertFalse((ProductState.DELISTED to ProductState.ACTIVE) in ProductTransitions.allowed)
        assertFalse((ProductState.ARCHIVED to ProductState.ACTIVE) in ProductTransitions.allowed)
        assertTrue(ProductState.entries.none { (it to it) in ProductTransitions.allowed })
    }

    // ---- the counting rules

    @Test
    fun `two failed loads are not enough`(): Unit = assertEquals(ProductState.ACTIVE, run(track(ProductState.ACTIVE), failed, failed).state)

    @Test
    fun `a good load resets the failed count`(): Unit =
        assertEquals(ProductState.ACTIVE, run(track(ProductState.ACTIVE), failed, failed, inStock, failed, failed).state)

    @Test
    fun `a failed load never counts toward delisting`() {
        // Two not-found loads, then failures: still not delisted.
        val t = run(track(ProductState.ACTIVE), gone, gone, failed, failed, failed, failed)
        assertEquals(ProductState.UNKNOWN, t.state)
        assertEquals(2, t.counters.notFoundLoads)
    }

    @Test
    fun `not found loads must come in a row, a good load starts the count again`(): Unit =
        assertEquals(ProductState.ACTIVE, run(track(ProductState.ACTIVE), gone, gone, inStock, gone, gone).state)

    @Test
    fun `a sold out product needs two in-stock loads in a row, out of stock starts the count again`() {
        assertEquals(ProductState.SOLD_OUT, run(track(ProductState.SOLD_OUT), inStock).state)
        assertEquals(ProductState.SOLD_OUT, run(track(ProductState.SOLD_OUT), inStock, outOfStock, inStock).state)
        assertEquals(ProductState.ACTIVE, run(track(ProductState.SOLD_OUT), inStock, outOfStock, inStock, inStock).state)
    }

    @Test
    fun `a failed load does not reset the restock count`(): Unit =
        assertEquals(ProductState.ACTIVE, run(track(ProductState.SOLD_OUT), inStock, failed, inStock).state)

    @Test
    fun `checks never touch an archived product`() {
        val archived = track(ProductState.ARCHIVED)
        assertEquals(archived, run(archived, inStock, outOfStock, failed, gone, gone, gone))
    }

    @Test
    fun `unarchive does nothing to a product that is not archived`() {
        val t = track(ProductState.ACTIVE)
        assertEquals(t, ProductTransitions.unarchive(t))
    }

    // ---- the acceptance property: only real not-found loads delist

    @Test
    fun `random check histories never delist a product unless 3 not found loads came in a row`() {
        val random = Random(20261218)
        val pool = listOf(inStock, outOfStock, failed, gone)
        repeat(5_000) {
            var t = track(ProductState.entries.filter { it != ProductState.ARCHIVED }[random.nextInt(4)])
            var run = 0 // not-found loads in a row, ignoring failed loads (they say nothing)
            repeat(30) {
                val result = pool[random.nextInt(pool.size)]
                val before = t
                t = ProductTransitions.next(t, result)
                when (result) {
                    gone -> run++
                    is CheckResult.Loaded -> run = 0
                    else -> Unit
                }
                if (t.state == ProductState.DELISTED && before.state != ProductState.DELISTED) {
                    assertTrue(result == gone && run >= ProductChecks.NOT_FOUND_FOR_DELISTED, "delisted by $result after $run")
                }
                if (t.state != before.state) assertTrue((before.state to t.state) in ProductTransitions.allowed)
                if (result is CheckResult.LoadFailed) assertTrue(t.state != ProductState.DELISTED || before.state == ProductState.DELISTED)
            }
        }
    }
}
