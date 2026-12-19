package autopost.pipeline

import autopost.core.domain.Outcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TemplateWordsTest {
    private val layout = """{"size":[100,100],"boxes":[
        {"text":"{title}","x":0,"y":0,"width":100,"height":20},
        {"text":{"en":"12 MONTHS","es":"12 MESES"},"x":0,"y":30,"width":100,"height":20}]}"""

    private fun parse(t: String) = Json.parseToJsonElement(t).jsonObject

    @Test
    fun `a box may hold one text per language, and the helper gets only that language`() {
        val es = (TemplateWords.resolve(parse(layout), "es") as Outcome.Ok).value
        val texts = es["boxes"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content }
        assertEquals(listOf("{title}", "12 MESES"), texts)
        assertTrue(TemplateWords.hasLanguage(layout, "en"))
    }

    @Test
    fun `a language the template's words lack is refused, never drawn in English`() {
        assertEquals(Outcome.Err(ImageError.TemplateWordsMissing("ar")), TemplateWords.resolve(parse(layout), "ar"))
        assertFalse(TemplateWords.hasLanguage(layout, "ar"))
    }

    @Test
    fun `one text with real words counts for English only, placeholders and numbers count for every language`() {
        val words = """{"size":[10,10],"boxes":[{"text":"BEST PRICE"}]}"""
        assertTrue(TemplateWords.hasLanguage(words, "en"))
        assertFalse(TemplateWords.hasLanguage(words, "es"))
        assertEquals(Outcome.Err(ImageError.TemplateWordsMissing("ar")), TemplateWords.resolve(parse(words), "ar"))
        val neutral = """{"size":[10,10],"boxes":[{"text":"{title}"},{"text":"{price} • 500"}]}"""
        assertTrue(TemplateWords.hasLanguage(neutral, "ar"))
        assertTrue(TemplateWords.hasLanguage(neutral, "zh"))
    }

    @Test
    fun `an @name or a link drawn on the image counts as a link, from the template or the product`() {
        assertEquals(false, TemplateWords.showsLink(layout, "es", mapOf("title" to "Coins 500")))
        assertEquals(true, TemplateWords.showsLink(layout, "es", mapOf("title" to "Coins by @shop_bot")))
        val withHandle = layout.replace("12 MESES", "Pide en t.me/shop_bot")
        assertEquals(true, TemplateWords.showsLink(withHandle, "es", mapOf("title" to "Coins")))
        assertEquals(false, TemplateWords.showsLink(withHandle, "en", mapOf("title" to "Coins")))
        assertNull(TemplateWords.showsLink(layout, "ar", emptyMap()), "unreadable in that language")
        assertEquals(
            listOf("{title}", "12 MONTHS", "12 MESES"),
            parse(layout)["boxes"]!!.jsonArray.flatMap {
                TemplateWords.allTexts(it.jsonObject["text"])!!
            },
        )
    }
}
