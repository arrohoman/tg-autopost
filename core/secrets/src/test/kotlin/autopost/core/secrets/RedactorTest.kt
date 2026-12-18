package autopost.core.secrets

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RedactorTest {
    private val registry = SecretRegistry()
    private val redactor = Redactor(registry)

    private fun assertGone(input: String, vararg leaks: String) {
        val out = redactor.redact(input)
        for (leak in leaks) assertFalse(out.contains(leak), "\"$leak\" leaked in: $out")
    }

    @Test
    fun `registered secret values are removed wherever they appear`() {
        val value = Secret.of("Zq8!plain-looking-value", registry).reveal()
        assertEquals("connecting with [secret] now", redactor.redact("connecting with $value now"))
        assertGone("""{"anything":"$value"}""", value)
    }

    @Test
    fun `phone numbers are removed`() {
        assertGone("Signing in +447700900123", "447700900123", "7700900123")
        assertGone("Signing in +44 7700 900-456", "7700 900-456")
        assertGone("phone=07700900789", "07700900789")
        assertGone("""{"phone_number":"447700900321"}""", "447700900321")
        assertGone("Phone: (202) 555-0143", "555-0143")
    }

    @Test
    fun `tokens and keys are removed`() {
        val botToken = "1234567890:AAexampleFakeTokenForTestsOnly_00000"
        assertGone("getUpdates for $botToken", botToken, "AAexampleFakeTokenForTestsOnly_00000")
        assertGone("api_hash=0123456789abcdef0123456789abcdef", "0123456789abcdef0123456789abcdef")
        assertGone("hash 0123456789abcdef0123456789ABCDEF00 here", "0123456789abcdef0123456789ABCDEF00")
        assertGone("x-api-key: sk-ant-api03-AbCdEf123456_-xyz", "sk-ant-api03-AbCdEf123456_-xyz")
        assertGone("key=AIzaSyA1234567890abcdefghijklmnopqrstu", "AIzaSyA1234567890abcdefghijklmnopqrstu")
        assertGone("page token EAABsbCS1iHgBAKZCZBZAZA1234567890abc", "EAABsbCS1iHgBAKZCZBZAZA1234567890abc")
        assertGone("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.e30.abc", "eyJhbGciOiJIUzI1NiJ9")
        assertGone("""{"password": "hunter2!", "pin": "482913"}""", "hunter2!", "482913")
        assertGone("database_key=x'0011'", "x'0011'")
    }

    @Test
    fun `ordinary log lines are left alone`() {
        val line = "2026-12-18T10:00:00Z INFO [scheduler] chat -1001234567890 planned 3 posts at 10:30, 12:00"
        assertEquals(line, redactor.redact(line))
        assertEquals(
            "Opened C:\\Users\\me\\AppData\\Local\\autopost\\data",
            redactor.redact("Opened C:\\Users\\me\\AppData\\Local\\autopost\\data"),
        )
    }
}
