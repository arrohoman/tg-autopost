package autopost.core.domain.kit

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CeilingTest {
    @Test
    fun `the stricter value wins, and a side that says nothing gives way`() {
        assertEquals(1, Ceiling.merge(3, 1, Strictness.atMost))
        assertEquals(24, Ceiling.merge(12, 24, Strictness.atLeast))
        assertEquals(false, Ceiling.merge(true, false, Strictness.onlyIfBoth))
        assertEquals(setOf(2), Ceiling.merge(setOf(1, 2), setOf(2, 3), Strictness.allowedByBoth()))
        assertEquals("every", Ceiling.merge("auto", "every", Strictness.ranked("every", "auto")))
        assertEquals(5, Ceiling.merge(null, 5, Strictness.atMost))
        assertEquals(5, Ceiling.merge(5, null, Strictness.atMost))
        assertNull(Ceiling.merge(null, null, Strictness.atMost))
    }

    @Test
    fun `a value above the ceiling is saved as the ceiling and says so`() {
        assertEquals(Ceiling.Checked(1, clamped = true), Ceiling.clamp(5, 1, Strictness.atMost))
        assertEquals(Ceiling.Checked(1, clamped = false), Ceiling.clamp(1, 1, Strictness.atMost))
        assertEquals(Ceiling.Checked(24, clamped = true), Ceiling.clamp(2, 24, Strictness.atLeast))
        assertEquals(Ceiling.Checked(7, clamped = false), Ceiling.clamp(7, null, Strictness.atMost))
    }

    @Test
    fun `the admin's word locks only the fields it covers`() {
        assertEquals(setOf("perDay"), Ceiling.locked(setOf("perDay", "gap"), setOf("perDay", "hours")))
        assertTrue(Ceiling.locked(emptySet<String>(), setOf("perDay")).isEmpty())
    }

    @Test
    fun `merging is order-free and never looser than either side`() {
        val random = Random(4)
        repeat(3_000) {
            val a = random.nextInt(50).takeIf { random.nextBoolean() }
            val b = random.nextInt(50).takeIf { random.nextBoolean() }
            val m = Ceiling.merge(a, b, Strictness.atMost)
            assertEquals(m, Ceiling.merge(b, a, Strictness.atMost))
            if (m != null) {
                assertFalse(a != null && m > a)
                assertFalse(b != null && m > b)
            }
        }
    }

    private enum class Mode { STRICT, LOOSE, NEW }

    @Test
    fun `a ranked value that is not listed is refused, never treated as strictest`() {
        val ranking = Strictness.ranked(Mode.STRICT, Mode.LOOSE)
        assertEquals(Mode.STRICT, Ceiling.merge(Mode.LOOSE, Mode.STRICT, ranking))
        assertFailsWith<IllegalArgumentException> { Ceiling.merge(Mode.NEW, Mode.STRICT, ranking) }
        assertFailsWith<IllegalArgumentException> { Strictness.rankedAll(Mode.entries, listOf(setOf(Mode.STRICT), setOf(Mode.LOOSE))) }
    }

    @Test
    fun `equally strict values keep the one already in place`() {
        val ranking = Strictness.rankedGroups(listOf(setOf(Mode.STRICT, Mode.NEW), setOf(Mode.LOOSE)))
        assertEquals(Mode.NEW, Ceiling.merge(Mode.NEW, Mode.STRICT, ranking))
        assertEquals(Mode.STRICT, Ceiling.merge(Mode.STRICT, Mode.NEW, ranking))
        assertFailsWith<IllegalArgumentException> { Strictness.rankedGroups(listOf(setOf(Mode.STRICT), setOf(Mode.STRICT))) }
    }
}
