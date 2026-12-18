package autopost.core.domain

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Reads a price a person typed into whole minor units. Never uses floats. Same rules as the Python helper's parser.
 *
 * A price is the number written next to a currency sign or code ("$4.99", "0.99 USD"). Other numbers in the text (a
 * "500 Diamonds" pack size) are never the price. Several different prices, or a bare number among words, mean no price:
 * a wrong price is worse than none (guardrail 14).
 */
object PriceText {
    private val symbols = mapOf("$" to "USD", "€" to "EUR", "£" to "GBP", "₹" to "INR", "৳" to "BDT", "₨" to "PKR")

    // Only currencies with two decimals, so "1.299 KWD" can never be read as 1299.
    private val codes = (
        "USD EUR GBP INR BDT PKR AUD CAD NZD CHF SEK NOK DKK PLN CZK HUF RON TRY AED SAR EGP ZAR NGN KES GHS BRL MXN ARS CLP COP PEN " +
            "SGD MYR THB PHP IDR CNY HKD TWD RUB UAH ILS QAR"
        ).split(" ").toSet()

    // A number: digits with an optional decimal part, or thousands groups of exactly three digits. A plain space is never a
    // thousands separator (only the no-break spaces are), and a number never runs into more digits, so "$12.99, 500 coins"
    // and "$12.99 2 left" read as 12.99.
    private const val NUMBER =
        """(?<![\d.,])(?:\d{1,3}(?:[.,\u00a0\u202f]\d{3})+(?:[.,]\d{1,2})?|\d+(?:[.,]\d{1,2})?)(?![\d]|[.,]\d)"""
    private val symbolPart = symbols.keys.joinToString("|") { Regex.escape(it) }
    private val codePart = codes.sorted().joinToString("|")

    // A sign is not a symbol when a letter sits in front of it ("C$" is Canadian dollars, not US).
    private val before = Regex("""(?<![A-Za-z])(?:(?<sym>$symbolPart)|\b(?<code>$codePart)\b)\s?(?<num>$NUMBER)""")
    private val after = Regex("""(?<num>$NUMBER)\s?(?:(?<sym>$symbolPart)|\b(?<code>$codePart)\b)""")
    private val bare = Regex(NUMBER)
    private val spaces = Regex("""[\u00a0\u202f]""")
    private const val MINOR_PER_UNIT = 100
    private const val THOUSANDS_DIGITS = 3

    /** A price needs a currency, written next to the number or given as [defaultCurrency] for a bare number. */
    fun parse(text: String, defaultCurrency: String? = null): Money? {
        val prices = (before.findAll(text) + after.findAll(text)).mapNotNull { m ->
            val currency = m.groups["sym"]?.value?.let { symbols[it] } ?: m.groups["code"]?.value
            // Compared without trailing zeros, so "$5.00" and "$5" are the same price (as in Python).
            m.groups["num"]?.value?.let(::amount)?.stripTrailingZeros()?.let { it to currency }
        }.toSet()
        return when {
            prices.size == 1 -> prices.single().let { (amount, currency) -> money(amount, currency) }
            prices.isNotEmpty() -> null
            // A number with no currency is a price only when it is all the text says.
            bare.matchEntire(text.trim()) != null -> amount(text.trim())?.let { money(it, defaultCurrency) }
            else -> null
        }
    }

    private fun money(amount: BigDecimal, currency: String?): Money? {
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
