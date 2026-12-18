package autopost.core.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Reads the same table as the Python helper's tests, so both sides read every example the same way. */
class PriceTextTest {
    private val table = Json.parseToJsonElement(File("../../helper-python/tests/price_cases.json").readText()).jsonObject

    private fun JsonArray.str(i: Int): String? = this[i].takeIf { it !is JsonNull }?.jsonPrimitive?.content

    private fun expected(minor: Any?, currency: String?): Money? = (minor as? Long)?.let { Money(it, checkNotNull(currency)) }

    @Test
    fun `the shared price table`() {
        val rows = table.getValue("text").jsonArray.map { it.jsonArray }
        assertTrue(rows.size > 40)
        val wrong = rows.mapNotNull { row ->
            val text = checkNotNull(row.str(0))
            val minor = row[2].takeIf { it !is JsonNull }?.jsonPrimitive?.long
            // Python leaves the currency empty for a bare number with no default; Kotlin's Money always has one, so no price.
            val want = if (minor != null && row.str(3) == null) null else expected(minor, row.str(3))
            val got = PriceText.parse(text, row.str(1))
            if (got == want) null else "\"$text\": got $got, want $want"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `a price field must be only the price`() {
        val wrong = table.getValue("field").jsonArray.map { it.jsonArray }.mapNotNull { row ->
            val text = checkNotNull(row.str(0))
            val want = expected(row[1].takeIf { it !is JsonNull }?.jsonPrimitive?.long, row.str(2))
            val got = PriceText.parseField(text)
            if (got == want) null else "\"$text\": got $got, want $want"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `prices are shown the usual way, without a space`() {
        assertEquals("$12.99", PriceText.show(Money(1299, "USD")))
        assertEquals("€4.99", PriceText.show(Money(499, "EUR")))
        assertEquals("£0.05", PriceText.show(Money(5, "GBP")))
        assertEquals("৳450.00", PriceText.show(Money(45000, "BDT")))
        assertEquals("12.99 AUD", PriceText.show(Money(1299, "AUD")))
        // The same on every PC: a Bangla or Arabic Windows locale must not change the digits.
        val saved = java.util.Locale.getDefault()
        try {
            listOf("bn-BD", "ar-EG", "fa-IR").forEach {
                java.util.Locale.setDefault(java.util.Locale.forLanguageTag(it))
                assertEquals("$12.09", PriceText.show(Money(1209, "USD")), it)
            }
        } finally {
            java.util.Locale.setDefault(saved)
        }
        // What is shown reads back as the same price.
        listOf(Money(1299, "USD"), Money(129950, "EUR"), Money(1299, "AUD")).forEach {
            assertEquals(it, PriceText.parse(PriceText.show(it)))
        }
    }
}
