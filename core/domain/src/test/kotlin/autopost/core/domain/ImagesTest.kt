package autopost.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImagesTest {
    private val withPrice = setOf("title", "price")
    private val withoutPrice = setOf("title")
    private val values = mapOf("title" to "Game Coins 500", "price" to "$4.99")

    private data class Spec(val version: Int = 1, val layout: String = "h1", val language: String = "en", val renderer: String = "r1")

    private fun key(used: Set<String>, v: Map<String, String> = values, spec: Spec = Spec()) =
        ImageKeys.key(TemplateRef("coins-card", spec.version, spec.layout), spec.language, ImageKeys.dataHash(used, v), spec.renderer)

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
        assertNotEquals(key(withPrice), key(withPrice, spec = Spec(version = 2)))
        assertNotEquals(key(withPrice), key(withPrice, spec = Spec(layout = "h2")))
        assertNotEquals(key(withPrice), key(withPrice, spec = Spec(language = "ar")))
    }

    @Test
    fun `a renderer or font update is a new image, never a reused old drawing`() {
        assertNotEquals(key(withPrice), key(withPrice, spec = Spec(renderer = "r2")))
    }

    @Test
    fun `prices are shown only in US dollars`() {
        assertTrue(autopost.core.domain.kit.PriceRules.canShow(Money(499, "USD")))
        assertFalse(autopost.core.domain.kit.PriceRules.canShow(Money(499, "EUR")))
        assertFalse(autopost.core.domain.kit.PriceRules.canShow(null))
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
