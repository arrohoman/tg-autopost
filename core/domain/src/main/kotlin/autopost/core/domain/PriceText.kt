package autopost.core.domain

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Reads a price written the usual way into whole minor units, and writes one back. Never uses floats.
 *
 * A price is a currency sign or code right next to one number: "$12.99", "12.99 USD", "€4,99". Anything else gives no
 * price, because a wrong price is worse than none (guardrail 14):
 * - other numbers in the text ("500 Diamonds - $4.99") are never the price;
 * - a number with spaces inside it, or next to another number across a space ("1 299,00 €", "$ 12 99", "$12.99 2 left"),
 *   is not a price: thousands are written with "," or ".";
 * - a range ("$4.99-9.99"), or several different prices in one text, is not a price;
 * - only currencies with two decimals are known, so "1.299 KWD" can never be read as 1299.
 *
 * The Python helper (autopost_helper/prices.py) follows the same rules, and both test suites read the same table
 * (helper-python/tests/price_cases.json).
 */
object PriceText {
    private val symbols = linkedMapOf("$" to "USD", "€" to "EUR", "£" to "GBP", "₹" to "INR", "৳" to "BDT", "₨" to "PKR")
    private val signOf = symbols.entries.associate { (sign, code) -> code to sign }

    val CODES: Set<String> = (
        "USD EUR GBP INR BDT PKR AUD CAD NZD CHF SEK NOK DKK PLN CZK HUF RON TRY AED SAR EGP ZAR NGN KES GHS BRL MXN ARS CLP COP PEN " +
            "SGD MYR THB PHP IDR CNY HKD TWD RUB UAH ILS QAR"
        ).split(" ").toSet()

    private const val GAP = "[ \\u00a0\\u202f]"
    private val symbolPart = symbols.keys.joinToString("|") { Regex.escape(it) }
    private val codePart = CODES.sorted().joinToString("|")

    // Not the second end of a range: no number and dash right before ("4.99-", "4.99 - ").
    private const val NOT_AFTER_RANGE = "(?<![0-9][-–])(?<![0-9] [-–])(?<![0-9][-–] )(?<![0-9] [-–] )"

    // One number: digits with up to two decimals, or thousands in groups of three after "," or ".". It may not touch other
    // digits or sit next to another number across a space, and may not be one end of a range.
    private val number = "(?<![0-9.,])(?<![0-9]$GAP)$NOT_AFTER_RANGE" +
        "(?:[0-9]{1,3}(?:[.,][0-9]{3})+(?:[.,][0-9]{1,2})?|[0-9]+(?:[.,][0-9]{1,2})?)" +
        "(?![0-9]|[.,][0-9])(?!$GAP[0-9])(?! ?[-–] ?(?:$symbolPart)? ?[0-9])"

    // A sign is not a symbol when a letter sits in front of it ("C$" is Canadian dollars, not US).
    private val before = Regex("(?<![A-Za-z])$NOT_AFTER_RANGE(?:(?<sym>$symbolPart)|\\b(?<code>$codePart)\\b)$GAP?(?<num>$number)")
    private val after = Regex("(?<num>$number)$GAP?(?:(?<sym>$symbolPart)|\\b(?<code>$codePart)\\b)")
    private val bare = Regex(number)
    private val digit = Regex("[0-9]")
    private const val MINOR_PER_UNIT = 100
    private const val THOUSANDS_DIGITS = 3

    private class Found(val money: Money, val number: String)

    /** The price in [text], or null when it holds no clear one. A bare number uses [defaultCurrency]. */
    fun parse(text: String, defaultCurrency: String? = null): Money? = find(text, defaultCurrency)?.money

    /**
     * For a field that should hold only a price (a "Price:" line, a page's price element): the price must account for
     * every digit in it, so "$ 12 99" or "Was $15, now $12.99" give no price.
     */
    fun parseField(text: String, defaultCurrency: String? = null): Money? {
        val found = find(text, defaultCurrency) ?: return null
        return found.money.takeIf { digit.findAll(text).count() == digit.findAll(found.number).count() }
    }

    /** The usual written form: "$12.99", "€4.99", or "12.99 AUD" for a currency with no sign here. */
    fun show(money: Money): String {
        val amount = "%d.%02d".format(money.minor / MINOR_PER_UNIT, money.minor % MINOR_PER_UNIT)
        return signOf[money.currency]?.let { "$it$amount" } ?: "$amount ${money.currency}"
    }

    private fun find(text: String, defaultCurrency: String?): Found? {
        val candidates = (before.findAll(text) + after.findAll(text)).mapNotNull { m ->
            val currency = m.groups["sym"]?.value?.let { symbols[it] } ?: m.groups["code"]?.value
            val raw = m.groups["num"]?.value ?: return@mapNotNull null
            // Compared without trailing zeros, so "$5.00" and "$5" are the same price (as in Python).
            amount(raw)?.stripTrailingZeros()?.let { Triple(it, currency, raw) }
        }.toList()
        val distinct = candidates.distinctBy { it.first to it.second }
        if (distinct.size == 1) {
            val (amount, currency, raw) = distinct.single()
            return money(amount, currency)?.let { Found(it, raw) }
        }
        if (distinct.isNotEmpty()) return null
        // A number with no currency is a price only when it is all the text says, and only with a known currency.
        val stripped = text.trim()
        if (bare.matchEntire(stripped) == null || (defaultCurrency != null && defaultCurrency !in CODES)) return null
        return amount(stripped)?.let { money(it, defaultCurrency) }?.let { Found(it, stripped) }
    }

    private fun money(amount: BigDecimal, currency: String?): Money? {
        val minor = amount.multiply(BigDecimal(MINOR_PER_UNIT)).setScale(0, RoundingMode.HALF_UP)
        return Money.orNull(minor.toBigIntegerExact().takeIf { it.bitLength() < Long.SIZE_BITS - 1 }?.toLong(), currency)
    }

    private fun amount(raw: String): BigDecimal? {
        val dots = raw.count { it == '.' }
        val commas = raw.count { it == ',' }
        val decimalSeparator = when {
            dots > 0 && commas > 0 -> if (raw.lastIndexOf('.') > raw.lastIndexOf(',')) '.' else ','
            dots + commas == 0 -> null
            else -> {
                val separator = if (dots > 0) '.' else ','
                val parts = raw.split(separator)
                // Repeated separators, or exactly three digits after a single one, are thousands.
                if (parts.size > 2 || parts.last().length == THOUSANDS_DIGITS) null else separator
            }
        }
        val digits = if (decimalSeparator == null) {
            raw.filter { it.isDigit() }
        } else {
            val cut = raw.lastIndexOf(decimalSeparator)
            raw.substring(0, cut).filter { it.isDigit() } + "." + raw.substring(cut + 1)
        }
        return digits.toBigDecimalOrNull()
    }
}
