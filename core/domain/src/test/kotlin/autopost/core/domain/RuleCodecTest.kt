package autopost.core.domain

import java.time.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RuleCodecTest {
    @Test
    fun `everything round-trips`() {
        val gen = RuleGen(seed = 21)
        repeat(2_000) {
            val rules = gen.ruleSet()
            assertEquals(Outcome.Ok(rules), RuleCodec.decode(RuleCodec.encode(rules)))
        }
    }

    @Test
    fun `hours are stored as readable spans`() {
        val hours = DailyHours.between(LocalTime.of(22, 0), LocalTime.of(2, 0))
        assertEquals("00:00-02:00,22:00-24:00", RuleCodec.encode(RuleSet(hours = hours))[RuleField.HOURS.key])
        assertEquals("", RuleCodec.encode(RuleSet(hours = DailyHours.NEVER))[RuleField.HOURS.key])
    }

    @Test
    fun `a bad value is an error, an unknown key is skipped`() {
        assertEquals(Outcome.Err(RuleCodecError("max_posts_per_day", "-1")), RuleCodec.decode(mapOf("max_posts_per_day" to "-1")))
        assertIs<Outcome.Err<*>>(RuleCodec.decode(mapOf("hours" to "21:00-10:00")))
        assertIs<Outcome.Err<*>>(RuleCodec.decode(mapOf("hours" to "10:00-25:00")))
        assertIs<Outcome.Err<*>>(RuleCodec.decode(mapOf("post_types" to "PHOTO,VIDEO")))
        assertIs<Outcome.Err<*>>(RuleCodec.decode(mapOf("languages" to "English")))
        assertEquals(Outcome.Ok(RuleSet(linksAllowed = true)), RuleCodec.decode(mapOf("links_allowed" to "true", "future_field" to "x")))
    }
}
