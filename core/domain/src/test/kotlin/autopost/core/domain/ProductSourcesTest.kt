package autopost.core.domain

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProductSourcesTest {
    private fun problem(address: String): SourceProblem = (SourcePolicy.hostOf(address) as Outcome.Err).error

    @Test
    fun `a normal address gives its lower-case host`() {
        assertEquals("shop.example", (SourcePolicy.hostOf("https://Shop.Example/list?page=2") as Outcome.Ok).value)
        assertEquals("shop.example", (SourcePolicy.hostOf("http://shop.example:8080/") as Outcome.Ok).value)
    }

    @Test
    fun `things that are not web addresses are refused`() {
        listOf("", "shop.example", "ftp://shop.example/x", "file:///c:/x", "javascript:alert(1)", "https://", "not a url at all").forEach {
            assertEquals(SourceProblem.NotAWebAddress, problem(it), it)
        }
    }

    @Test
    fun `addresses with a password in them are refused`(): Unit =
        assertEquals(SourceProblem.HasPassword, problem("https://user:pw@shop.example/"))

    @Test
    fun `a trailing dot, capitals and the other names of the social sites do not get round the list`() {
        listOf(
            "https://reddit.com./r/x",
            "https://REDDIT.COM/r/x",
            "https://www.facebook.com./p",
            "https://fb.com/p",
            "https://redd.it/abc",
            "https://scontent.fbcdn.net/i.jpg",
            "https://pbs.twimg.com/i.jpg",
            "https://threads.net/@x",
        ).forEach { assertIs<SourceProblem.NeverRead>(problem(it), it) }
    }

    @Test
    fun `IP addresses, localhost and network-only names are never listable`() {
        listOf(
            "http://127.0.0.1/x",
            "http://10.0.0.5:8080/x",
            "http://[::1]/x",
            "http://localhost/x",
            "http://printer.local/x",
            "http://db.internal/x",
        )
            .forEach { assertEquals(SourceProblem.NotPublic, problem(it), it) }
    }

    @Test
    fun `social sites are never listable, subdomains included`() {
        listOf(
            "https://quora.com/x",
            "https://www.quora.com/x",
            "https://old.reddit.com/r/x",
            "https://x.com/a",
            "https://m.facebook.com/p",
        )
            .forEach { assertIs<SourceProblem.NeverRead>(problem(it), it) }
        assertTrue(SourcePolicy.hostOf("https://notquora.com/") is Outcome.Ok)
    }

    // ---- schedule

    @Test
    fun `offsets spread sources evenly over two hours`() {
        assertEquals(listOf(0L, 30L, 60L, 90L), (0 until 4).map { CheckSchedule.offset(it, 4).toMinutes() })
        assertEquals(Duration.ZERO, CheckSchedule.offset(0, 1))
        assertFailsWith<IllegalArgumentException> { CheckSchedule.offset(4, 4) }
        assertFailsWith<IllegalArgumentException> { CheckSchedule.offset(0, 0) }
    }

    @Test
    fun `next run is the first moment at or after now that matches the offset`() {
        val start = Instant.parse("2026-12-18T10:00:00Z") // an even two-hour boundary since the epoch
        val offset = Duration.ofMinutes(30)
        assertEquals(start.plusSeconds(30 * 60), CheckSchedule.nextRun(start, offset))
        assertEquals(start.plusSeconds(30 * 60), CheckSchedule.nextRun(start.plusSeconds(30 * 60), offset))
        assertEquals(start.plusSeconds(150 * 60), CheckSchedule.nextRun(start.plusSeconds(30 * 60 + 1), offset))
        assertEquals(start, CheckSchedule.nextRun(start, Duration.ZERO))
    }

    @Test
    fun `every source runs once per window and no two share a minute while there are at most 120 of them`() {
        val now = Instant.parse("2026-12-18T10:17:00Z")
        val runs = (0 until 60).map { CheckSchedule.nextRun(now, CheckSchedule.offset(it, 60)) }
        assertEquals(60, runs.toSet().size)
        assertTrue(runs.all { it >= now && Duration.between(now, it) < CheckSchedule.INTERVAL })
    }
}
