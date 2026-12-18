package autopost.core.domain

import java.math.BigInteger
import java.util.Locale

/**
 * Reads a price written the usual way into whole minor units, and writes one back. Never uses floats.
 *
 * A price is a currency sign or code right next to one well-formed number: "$12.99", "12.99 USD", "€4,99",
 * "$1,299.50", "1.299,50 EUR". Anything else gives no price, because a wrong price is worse than none (guardrail 14):
 * - the number is well formed: no leading zeros, thousands in groups of three with one separator throughout, and a
 *   decimal part of exactly two digits after the other separator ("$1,000,00", "$0.999", "$4.5" are not prices);
 * - it touches no other number: nothing inside it ("1 299,00", "CHF 1'234.50", "$12½") and no number joined to it
 *   ("$4.99/9.99", "$12.99 2 left");
 * - it is not one end of a range ("$4.99-9.99", "$4.99 to 9.99", "$4.99~9.99");
 * - the text names one currency only ("$12.99 (CAD)", "C$ 12.99"), and only currencies with two decimals are known;
 * - several different prices in one text are not a price.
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

    // Spelled out, so Kotlin and Python (whose \s and \S differ on no-break spaces) mean the same thing.
    private const val WS = "[ \\t\\r\\n\\u00a0\\u202f\\u2009]"
    private const val NWS = "[^ \\t\\r\\n\\u00a0\\u202f\\u2009]"
    private val symbolPart = symbols.keys.joinToString("|") { Regex.escape(it) }
    private val codePart = CODES.sorted().joinToString("|")
    private val codeWord = "(?<![A-Za-z0-9_])(?:$codePart)(?![A-Za-z0-9_])"

    // A well-formed number: "1,299.50" or "1.299,50" (thousands), or "1299", "12.99", "12,99".
    private const val NUMBER = "(?:[1-9][0-9]{0,2}(?:,[0-9]{3})+(?:\\.[0-9]{2})?" +
        "|[1-9][0-9]{0,2}(?:\\.[0-9]{3})+(?:,[0-9]{2})?" +
        "|(?:0|[1-9][0-9]*)(?:[.,][0-9]{2})?)" +
        "(?![0-9]|[.,][0-9])"

    // A sign is not a symbol when a letter sits right in front of it ("C$" is Canadian dollars, not US).
    private val before = Regex("(?:(?<![A-Za-z])(?<sym>$symbolPart)|(?<code>$codeWord))$GAP?(?<num>$NUMBER)")
    private val after = Regex("(?<![0-9.,])(?<num>$NUMBER)$GAP?(?:(?<sym>$symbolPart)|(?<code>$codeWord))")
    private val bare = Regex(NUMBER)
    private val anyCode = Regex(codeWord)
    private val anySign = Regex("(?<letter>[A-Za-z])?(?<sym>$symbolPart)")
    private val rangeAfter = Regex("$WS*(?:-|–|—|~|(?i:to)(?![A-Za-z]))$WS*(?:$symbolPart|$codePart)?$WS*[0-9]")
    private val rangeBefore = Regex("[0-9]$WS*(?:-|–|—|~|(?<![A-Za-z])(?i:to))$WS*\$")
    private val runAfter = Regex("$NWS*")
    private val runBefore = Regex("$NWS*\$")
    private val gapDigitAfter = Regex("$GAP$NWS*[0-9]")
    private val digitGapBefore = Regex("[0-9]$NWS*$GAP\$")
    private const val UNKNOWN = "?"
    private const val MINOR_PER_UNIT = 100
    private const val DECIMALS = 2
    private val maxMinor = BigInteger.valueOf(Money.MAX_MINOR)
    private val numberTypes = setOf(Character.DECIMAL_DIGIT_NUMBER, Character.OTHER_NUMBER, Character.LETTER_NUMBER)

    private class Found(val money: Money, val number: String)

    /** The price in [text], or null when it holds no clear one. A bare number uses [defaultCurrency]. */
    fun parse(text: String, defaultCurrency: String? = null): Money? = find(text, defaultCurrency)?.money

    /**
     * For a field that should hold only a price (a "Price:" line, a page's price element): the price must account for
     * every digit in it, so "$ 12 99" or "Was $15, now $12.99" give no price.
     */
    fun parseField(text: String, defaultCurrency: String? = null): Money? {
        val found = find(text, defaultCurrency) ?: return null
        return found.money.takeIf { text.count(::isNumberChar) == found.number.count { it.isDigit() } }
    }

    /** The usual written form: "$12.99", "€4.99", or "12.99 AUD" for a currency with no sign here. Same on every PC. */
    fun show(money: Money): String {
        val amount = String.format(Locale.ROOT, "%d.%02d", money.minor / MINOR_PER_UNIT, money.minor % MINOR_PER_UNIT)
        return signOf[money.currency]?.let { "$it$amount" } ?: "$amount ${money.currency}"
    }

    private fun isNumberChar(ch: Char): Boolean = Character.getType(ch).toByte() in numberTypes

    private fun currenciesNamed(text: String): Set<String> = anyCode.findAll(text).map { it.value }.toSet() +
        anySign.findAll(text).map { m -> if (m.groups["letter"] != null) UNKNOWN else symbols.getValue(m.groups["sym"]!!.value) }

    /** The number touches no other number (across marks, or across one space) and is not one end of a range. */
    private fun standsAlone(text: String, match: MatchResult): Boolean {
        val num = match.groups["num"] ?: return false
        val start = num.range.first
        val end = num.range.last + 1
        val head = text.substring(0, start)
        val near = runAfter.matchAt(text, end)?.value.orEmpty() + runBefore.find(head)?.value.orEmpty()
        val ranged = listOf(end, match.range.last + 1).any { rangeAfter.matchAt(text, it) != null } ||
            rangeBefore.containsMatchIn(text.substring(0, match.range.first)) ||
            rangeBefore.containsMatchIn(head)
        return near.none(::isNumberChar) && gapDigitAfter.matchAt(text, end) == null && !digitGapBefore.containsMatchIn(head) && !ranged
    }

    private fun find(text: String, defaultCurrency: String?): Found? {
        val found = linkedMapOf<Pair<Long, String>, String>()
        (before.findAll(text) + after.findAll(text)).filter { standsAlone(text, it) }.forEach { m ->
            val currency = m.groups["sym"]?.value?.let { symbols[it] } ?: m.groups["code"]!!.value
            val number = m.groups["num"]!!.value
            minor(number)?.let { found.putIfAbsent(it to currency, number) }
        }
        if (found.isNotEmpty()) {
            if (found.size != 1 || currenciesNamed(text).size != 1) return null
            val (key, number) = found.entries.single()
            return Money.orNull(key.first, key.second)?.let { Found(it, number) }
        }
        // A number with no currency is a price only when it is all the text says, and only with a known currency.
        val stripped = text.trim()
        if (bare.matchEntire(stripped) == null || (defaultCurrency != null && defaultCurrency !in CODES)) return null
        return minor(stripped)?.let { Money.orNull(it, defaultCurrency) }?.let { Found(it, stripped) }
    }

    /** Whole minor units of a well-formed number: the last separator followed by exactly two digits is the decimal point. */
    private fun minor(number: String): Long? {
        val cut = number.length - DECIMALS - 1
        val hasCents = number.length > DECIMALS + 1 && number[cut] in ".,"
        val whole = if (hasCents) number.substring(0, cut) else number
        val cents = if (hasCents) number.substring(cut + 1) else "00"
        val value = BigInteger(whole.filter { it.isDigit() } + cents)
        return value.takeIf { it <= maxMinor }?.toLong()
    }
}
