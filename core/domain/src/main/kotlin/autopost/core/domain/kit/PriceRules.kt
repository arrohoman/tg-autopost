package autopost.core.domain.kit

import autopost.core.domain.Defaults
import autopost.core.domain.Money
import autopost.core.domain.PriceText
import java.time.Duration
import java.time.Instant

/**
 * The one home for price checks (CLAUDE.md, core/domain/kit): the price-jump hold, the "no typed prices" check on post
 * text, and the honest "was" price. Guardrail 14: posts state the real price and make no false claims.
 */
object PriceRules {
    /** A "was" price must be the lowest real price in this many days before the offer. */
    val WAS_PRICE_WINDOW: Duration = Duration.ofDays(30)

    private const val PERCENT_BASE = 100L

    /**
     * Prices are always shown in US dollars (owner, 2026-12-19): post text and images change language, never currency.
     * A product priced in anything else has no price that can be shown, so nothing showing a price is made for it.
     */
    const val SHOWN_CURRENCY = "USD"

    /** The price can be shown in a post or an image: there is one, and it is in US dollars. */
    fun canShow(price: Money?): Boolean = price != null && price.currency == SHOWN_CURRENCY

    /**
     * Does a newly seen price wait for a person before it is used? A change of [percent] or more either way (default
     * from Settings, 30%), or a change of currency, holds the product's posts until a person confirms the new price.
     * The same price never holds, and a missing price on either side never does.
     */
    fun holds(confirmed: Money?, seen: Money?, percent: Int = Defaults.PRICE_JUMP_PERCENT): Boolean {
        if (confirmed == null || seen == null || confirmed == seen) return false
        if (confirmed.currency != seen.currency) return true
        val change = kotlin.math.abs(seen.minor - confirmed.minor)
        return change * PERCENT_BASE >= confirmed.minor * percent
    }

    // A currency sign, a known code, or a currency word in English or a launch language, next to any digit
    // (ASCII or native: "৳৫০০", "₹५००", "۵۰۰ روپے"). Over-matching is fine here: a post text has no business with either.
    // 元 is the yuan, but 元宝 is an in-game currency, not money.
    private const val SIGN = "(?:[$€£₹৳₨¥₩₽₺₦₱₫¢]|元(?![宝寶]))"

    // English and the launch markets' own words (the price is always shown in US dollars, but a typed price in any currency
    // is still a typed price): US dollars and cents in each launch language, dong, yuan and kuai, ruble, shilling, rand,
    // dirham, riyal, peso, real. Words that take endings (Russian, Arabic plurals) match any ending.
    private const val WORDS =
        "dollars?|dólar(?:es)?|dolar(?:es)?|dólares|euros?|pounds?|rupees?|cents?|centavos?|céntimos?|centimes?|" +
            "taka|tk|rs\\.?|টাকা|রুপি|रुपये|रुपए|रु\\.?|روپے|روپیہ|" +
            "ریال\\p{L}*|ريال\\p{L}*|دولار\\p{L}*|درهم|دراهم|دينار|جنيه|سنت\\p{L}*|" +
            "đồng|dong|đô(?:[ \\u00a0]la)?|đ|vnd|美元|美金|美刀|块|塊|人民币|yuan|rmb|cny|" +
            "долл\\p{L}*|руб\\.?|рубл\\p{L}*|цент\\p{L}*|" +
            "ksh|tsh|kes|tzs|shillings?|dola|dolyar|idola|amadola|rand|pesos?|piso|reais|reales|real"
    private val CODES = PriceText.CODES.joinToString("|")

    // Codes only in capitals ("TRY 3" is lira, "try 3 packs" is not); the common ones and the words in any case.
    private val CURRENCY = "(?:$SIGN|(?<![\\p{L}])(?:(?-i:$CODES)|usd|eur|gbp|inr|bdt|pkr|$WORDS)(?![\\p{L}]))"
    private const val GAP = "[ \\u00a0\\u202f]?"
    private const val DIGIT = "\\p{Nd}"

    // Chinese numerals before a yuan or dollar word: "五元", "十块", "两美元".
    private const val HAN_NUMBER = "[零〇一二两三四五六七八九十百千万萬]+"
    private const val HAN_MONEY = "(?:美元|美金|元(?![宝寶])|块|塊)"

    // "100 nghìn đồng", "5 тыс. руб", "2 mil pesos", "1.50 US dollars": a size word or "US" may sit between the number
    // and the currency.
    private const val BETWEEN = "(?:nghìn|ngàn|triệu|k|mil|mille|millions?|thousands?|тыс\\.?|млн\\.?|千|万|萬|elfu|alfu|us|u\\.s\\.)"
    private val currencyNextToDigit = Regex(
        "$CURRENCY$GAP$DIGIT|$DIGIT$GAP(?:$BETWEEN$GAP)?$CURRENCY|$HAN_NUMBER$GAP$HAN_MONEY",
        RegexOption.IGNORE_CASE,
    )

    // South African rand, "R99" or "R 99": a capital R on its own, then a number that ends there. Only in English and
    // Zulu text, where a price in rand is likely; "R6 Credits" (a game) is protected by its name, not by this rule.
    private val rand = Regex("(?<![\\p{L}\\p{N}])R ?\\p{Nd}+(?:[.,]\\p{Nd}+)?(?![\\p{L}\\p{N}])")
    private val RAND_LANGUAGES = setOf("", "en", "zu")

    // In Vietnamese, "50k" is money (50,000 dong) in everyday writing.
    private val vietnameseK = Regex("(?<![\\p{L}\\p{N}])\\p{Nd}+(?:[.,]\\p{Nd}+)?[ \\u00a0]?k(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)

    /**
     * Post text never carries a typed price: prices are the `{price}` placeholder, filled at send time (CLAUDE.md
     * coding conventions). Returns the typed prices found, so a validator can refuse the text and say where. The text is
     * normalised first (NFKC), so full-width "＄５" is read as "$5". [language] turns on the forms only one market uses.
     */
    fun typedPrices(text: String, language: String = ""): List<String> {
        val plain = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
        val found = currencyNextToDigit.findAll(plain).map { it.value }.toMutableList()
        if (language in RAND_LANGUAGES) found += rand.findAll(plain).map { it.value }
        if (language == "vi") found += vietnameseK.findAll(plain).map { it.value }
        return found
    }

    /** One price a product really had, from its history. */
    data class PricePoint(val at: Instant, val price: Money)

    /**
     * A "was" price is honest only if it is above the [offer] price and equals the lowest real price in the
     * [WAS_PRICE_WINDOW] before the offer starts ([offerStart]), in the same currency. Prices during the offer do not
     * count, and no history in the window means no "was" price may be shown.
     */
    fun isHonestWasPrice(was: Money, offer: Money, offerStart: Instant, history: List<PricePoint>): Boolean {
        if (was.currency != offer.currency || was.minor <= offer.minor) return false
        val from = offerStart.minus(WAS_PRICE_WINDOW)
        val lowest = history.filter { !it.at.isBefore(from) && it.at.isBefore(offerStart) && it.price.currency == was.currency }
            .minOfOrNull { it.price.minor } ?: return false
        return was.minor == lowest
    }
}
