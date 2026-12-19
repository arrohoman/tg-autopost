package autopost.core.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApprovalBotRulesTest {
    private val now = Instant.parse("2026-12-20T10:00:00Z")

    @Test
    fun `a pairing code has six digits, lasts ten minutes and works once`() {
        val codes = PairingCodes(Random(1))
        val code = codes.issue("owner", now)
        assertTrue(Regex("[0-9]{6}").matches(code))
        assertEquals("owner", codes.redeem(code, now.plus(Duration.ofMinutes(9))))
        assertNull(codes.redeem(code, now.plus(Duration.ofMinutes(9))), "once")
        val late = codes.issue("member:1", now)
        assertNull(codes.redeem(late, now.plus(PairingCodes.LIFETIME)), "ten minutes is the end")
    }

    @Test
    fun `a new code replaces the person's old one, and wrong tries end every open code`() {
        val codes = PairingCodes(Random(2))
        val first = codes.issue("owner", now)
        val second = codes.issue("owner", now)
        assertNotEquals(first, second)
        assertNull(codes.redeem(first, now))
        val other = codes.issue("member:1", now)
        repeat(PairingCodes.MAX_WRONG_TRIES) { assertNull(codes.redeem("x$it", now)) }
        assertNull(codes.redeem(second, now))
        assertNull(codes.redeem(other, now))
        assertTrue(!codes.hasOpenCode("owner", now))
    }

    @Test
    fun `button data round-trips, fits 64 bytes and anything else is refused`() {
        val hash = "0123456789abcdef"
        val buttons = listOf(
            BotButton.Approve(Long.MAX_VALUE, hash),
            BotButton.Reject(1, hash),
            BotButton.RejectBecause(2, hash, RejectReason.BAD_IMAGE),
            BotButton.Edit(3, hash),
            BotButton.KeepPosting(4),
            BotButton.PauseProduct(5),
            BotButton.ArchiveProduct(6),
        )
        buttons.forEach { b ->
            val data = BotButton.encode(b)
            assertTrue(data.toByteArray().size <= BotButton.MAX_BYTES)
            assertEquals(b, BotButton.parse(data))
        }
        listOf(
            "", "a", "a:1", "a:1:XYZ", "a:0:$hash", "a:-1:$hash", "z:1:$hash", "rr:1:$hash:99", "rr:1:$hash", "k:1:$hash",
            "a:1:${hash}0", "a:1:$hash:extra", "k:abc", "a:99999999999999999999:$hash", "x".repeat(70),
        ).forEach { assertNull(BotButton.parse(it), it) }
        assertEquals(hash, BotButton.hashOf(hash + "ffff"))
    }

    @Test
    fun `commands are read plainly, and only six digits pair`() {
        assertEquals(BotCommand.Pair("123456"), BotCommand.parse(" 123456 "))
        assertEquals(BotCommand.Pair("123456"), BotCommand.parse("/start 123456"))
        assertEquals(BotCommand.Pair("123456"), BotCommand.parse("/pair 123456"))
        assertEquals(BotCommand.Help, BotCommand.parse("/start"))
        assertEquals(BotCommand.Help, BotCommand.parse("/pair 12345"))
        assertEquals(BotCommand.Queue, BotCommand.parse("/queue@autopost_bot"))
        assertEquals(BotCommand.PauseAll, BotCommand.parse("/PauseAll"))
        assertEquals(BotCommand.Unpair, BotCommand.parse("/unpair"))
        assertEquals(BotCommand.Words("Hola {price}"), BotCommand.parse("Hola {price}"))
    }

    @Test
    fun `the daily summary is due once a day from nine in the owner's zone`() {
        val zone = ZoneId.of("Asia/Dhaka")
        val morning = Instant.parse("2026-12-20T02:30:00Z") // 08:30 in Dhaka
        val nine = Instant.parse("2026-12-20T03:00:00Z")
        assertTrue(!DailySummaryRule.isDue(null, morning, zone))
        assertTrue(DailySummaryRule.isDue(null, nine, zone))
        assertTrue(!DailySummaryRule.isDue(LocalDate.of(2026, 12, 20), nine, zone))
        assertTrue(DailySummaryRule.isDue(LocalDate.of(2026, 12, 19), nine, zone))
    }
}
