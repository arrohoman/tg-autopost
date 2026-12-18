package autopost.core.secrets

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecretTest {
    @Test
    fun `toString and string templates never show the value`() {
        val secret = Secret.of("super-secret-value", SecretRegistry())
        assertEquals(Secret.MASK, secret.toString())
        assertFalse("token is $secret".contains("super-secret-value"))
        assertFalse(listOf(secret).toString().contains("super-secret-value"))
        assertEquals("super-secret-value", secret.reveal())
    }

    @Test
    fun `values are registered for redaction`() {
        val registry = SecretRegistry()
        Secret.of("abcdef-long-enough", registry)
        Secret.of("short", registry)
        assertEquals(listOf("abcdef-long-enough"), registry.snapshot())
    }

    @Test
    fun `compares values without exposing them`() {
        val r = SecretRegistry()
        assertTrue(Secret.of("same-value", r).sameValueAs(Secret.of("same-value", r)))
        assertFalse(Secret.of("same-value", r).sameValueAs(Secret.of("other-value", r)))
    }

    @Test
    fun `secret names are safe file names`() {
        SecretName.tdlibDatabaseKey(7).also { assertEquals("tdlib.7.db_key", it.value) }
        assertEquals("ai.gemini.key", SecretName.cloudAiKey("Gemini").value)
        for (bad in listOf("", "../x", "A", "a/b", "a b", "a\\b")) {
            kotlin.test.assertFailsWith<IllegalArgumentException> { SecretName(bad) }
        }
    }

    @Test
    fun `pin hash verifies the right pin only`() {
        val stored = PinHasher.hash("482913".toCharArray(), iterations = 1_000)
        assertTrue(PinHasher.verify("482913".toCharArray(), stored))
        assertFalse(PinHasher.verify("482914".toCharArray(), stored))
        assertEquals("PinHash(****)", stored.toString())
    }
}
