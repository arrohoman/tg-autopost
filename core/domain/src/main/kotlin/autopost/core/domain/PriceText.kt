package autopost.core.domain

import java.math.BigDecimal
import java.math.RoundingMode

/** Reads a price a person typed ("4.99 USD", "$1,299.50", "12,50 €") into whole minor units. Never uses floats. */
object PriceText {
    private val symbols = mapOf("$" to "USD", "€" to "EUR", "£" to "GBP", "₹" to "INR", "৳" to "BDT", "₨" to "PKR")
    private val number = Regex("""\d[\d.,\u00a0\u202f ]*\d|\d""")
    private val iso = Regex("""\b([A-Z]{3})\b""")
    private val spaces = Regex("""[\u00a0\u202f ]""")
    private const val MINOR_PER_UNIT = 100
    private const val THOUSANDS_DIGITS = 3

    /** A price needs a currency, written in the text or given as [defaultCurrency]. Otherwise it is not a price. */
    fun parse(text: String, defaultCurrency: String? = null): Money? {
        val amount = number.find(text)?.value?.let(::amount) ?: return null
        val currency = symbols.entries.firstOrNull { it.key in text }?.value ?: iso.find(text)?.groupValues?.get(1) ?: defaultCurrency
        val minor = amount.multiply(BigDecimal(MINOR_PER_UNIT)).setScale(0, RoundingMode.HALF_UP)
        return Money.orNull(minor.toBigIntegerExact().takeIf { it.bitLength() < Long.SIZE_BITS - 1 }?.toLong(), currency)
    }

    private fun amount(raw: String): BigDecimal? {
        val cleaned = raw.replace(spaces, "")
        val dots = cleaned.count { it == '.' }
        val commas = cleaned.count { it == ',' }
        val decimalSeparator = when {
            dots > 0 && commas > 0 -> if (cleaned.lastIndexOf('.') > cleaned.lastIndexOf(',')) '.' else ','
            dots + commas == 0 -> null
            else -> {
                val separator = if (dots > 0) '.' else ','
                val parts = cleaned.split(separator)
                // Repeated separators, or exactly three digits after a single one, are thousands.
                if (parts.size > 2 || parts.last().length == THOUSANDS_DIGITS) null else separator
            }
        }
        val digits = if (decimalSeparator == null) {
            cleaned.filter { it.isDigit() }
        } else {
            val cut = cleaned.lastIndexOf(decimalSeparator)
            cleaned.substring(0, cut).filter { it.isDigit() } + "." + cleaned.substring(cut + 1)
        }
        return digits.toBigDecimalOrNull()
    }
}
