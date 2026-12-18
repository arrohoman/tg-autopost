package autopost.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImagesTest {
    private val withPrice = setOf("title", "price")
    private val withoutPrice = setOf("title")
    private val values = mapOf("title" to "Game Coins 500", "price" to "$4.99")

    private fun key(used: Set<String>, v: Map<String, String> = values, version: Int = 1, layout: String = "h1", language: String = "en") =
        ImageKeys.key("coins-card", version, layout, language, ImageKeys.dataHash(used, v))

    @Test
    fun `the same data gives the same key, so the file is reused`() {
        assertEquals(key(withPrice), key(withPrice, values.toMap()))
        assertTrue(Regex("[0-9a-f]{64}").matches(key(withPrice)))
    }

    @Test
    fun `a price change re-renders only a template that shows the price`() {
        val newPrice = values + ("price" to "$5.49")
        assertNotEquals(key(withPrice), key(withPrice, newPrice))
        assertEquals(key(withoutPrice), key(withoutPrice, newPrice))
    }

    @Test
    fun `values a template does not draw change nothing, values it draws change the key`() {
        assertEquals(key(withoutPrice), key(withoutPrice, values + ("stock" to "12")))
        assertNotEquals(key(withoutPrice), key(withoutPrice, values + ("title" to "Game Coins 600")))
    }

    @Test
    fun `a new template version, layout or language is a new image`() {
        assertNotEquals(key(withPrice), key(withPrice, version = 2))
        assertNotEquals(key(withPrice), key(withPrice, layout = "h2"))
        assertNotEquals(key(withPrice), key(withPrice, language = "ar"))
    }

    @Test
    fun `parts cannot shift from one field to the next`() {
        assertNotEquals(ImageKeys.sha256(listOf("ab", "c")), ImageKeys.sha256(listOf("a", "bc")))
        assertNotEquals(
            ImageKeys.dataHash(setOf("a", "b"), mapOf("a" to "xy", "b" to "")),
            ImageKeys.dataHash(setOf("a", "b"), mapOf("a" to "x", "b" to "y")),
        )
    }

    @Test
    fun `placeholders are read the same way as the renderer reads them`() {
        assertEquals(setOf("title", "price"), ImageKeys.placeholders(listOf("{title}", "Only {price}!", "{NotOne} {also-not}")))
    }

    @Test
    fun `English first plus the owner's 10, Arabic right to left`() {
        assertEquals(listOf("en", "es", "pt", "vi", "fil", "zh", "ar", "ru", "fr", "zu", "sw"), LaunchLanguages.ALL.map { it.code })
        assertEquals(listOf("ar"), LaunchLanguages.ALL.filter { it.rightToLeft }.map { it.code })
        assertNull(LaunchLanguages.byCode("bn"))
    }
}
