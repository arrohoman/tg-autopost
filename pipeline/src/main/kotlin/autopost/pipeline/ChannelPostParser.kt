package autopost.pipeline

import autopost.core.domain.Money
import autopost.core.domain.Outcome
import autopost.core.domain.PriceText
import autopost.core.domain.ProductListing
import autopost.core.domain.ProductType
import autopost.core.domain.flatMap
import autopost.core.domain.map

/**
 * The agreed format of a product post in the owner's channel. The first line is `#product`; then one `Key: value` per
 * line (a description may run over several lines). Keys are not case-sensitive.
 *
 * ```
 * #product
 * Title: Game Coins 500
 * Type: coins            (coins, gift card or subscription; optional, the channel's own type is the default)
 * Price: 4.99 USD
 * Stock: in stock        (in stock, sold out, or a number; optional, in stock is the default)
 * Link: https://shop.example/coins-500
 * Description: 500 coins, delivered at once.
 * ```
 *
 * Anything else the owner writes in the channel is not a product post and is left alone.
 */
object ChannelPostParser {
    const val MARKER = "#product"

    sealed interface Parsed {
        /** [productType] is null when the post does not say; the channel's own type applies. */
        data class Product(val listing: ProductListing, val productType: ProductType?) : Parsed

        data object NotAProductPost : Parsed

        /** A product post that cannot be used as written. The owner is told why. */
        data class Invalid(val reason: String) : Parsed
    }

    private val keyLine = Regex("""^\s*([A-Za-z]+)\s*:\s*(.*)$""")
    private val keys = setOf("title", "name", "type", "price", "stock", "link", "description")
    private val outWords = listOf("sold out", "out of stock", "unavailable", "sold-out")
    private val inWords = listOf("in stock", "available")

    fun parse(messageId: Long, text: String): Parsed {
        val lines = text.lines()
        if (lines.firstOrNull()?.trim()?.lowercase() != MARKER) return Parsed.NotAProductPost
        val fields = readFields(lines.drop(1))
        val built = title(fields).flatMap { title ->
            price(fields).flatMap { price ->
                type(fields).flatMap { type ->
                    stock(fields).map { stock ->
                        val listing = ProductListing(
                            "msg:$messageId",
                            title,
                            fields["description"]?.trim().orEmpty(),
                            "",
                            fields["link"]?.trim().orEmpty(),
                            price,
                            stock,
                        )
                        Parsed.Product(listing, type)
                    }
                }
            }
        }
        return when (built) {
            is Outcome.Ok -> built.value
            is Outcome.Err -> Parsed.Invalid(built.error)
        }
    }

    private fun title(fields: Map<String, String>): Outcome<String, String> {
        val title = (fields["title"] ?: fields["name"])?.trim().orEmpty()
        return if (title.isEmpty()) Outcome.Err("the post has no Title") else Outcome.Ok(title)
    }

    private fun price(fields: Map<String, String>): Outcome<Money, String> {
        val text = fields["price"]?.trim().orEmpty()
        if (text.isEmpty()) return Outcome.Err("the post has no Price")
        return PriceText.parseField(text)?.let { Outcome.Ok(it) } ?: Outcome.Err("the price \"$text\" is not a number with a currency")
    }

    /** Null when the post does not say; the channel's own type then applies. */
    private fun type(fields: Map<String, String>): Outcome<ProductType?, String> {
        val text = fields["type"] ?: return Outcome.Ok(null)
        return typeOf(text)?.let { Outcome.Ok(it) } ?: Outcome.Err("the type \"${text.trim()}\" is not coins, gift card or subscription")
    }

    private fun stock(fields: Map<String, String>): Outcome<Boolean, String> =
        stockOf(fields["stock"])?.let { Outcome.Ok(it) } ?: Outcome.Err("the stock \"${fields["stock"]?.trim()}\" is not understood")

    private fun readFields(lines: List<String>): Map<String, String> {
        val fields = linkedMapOf<String, String>()
        var key: String? = null
        for (line in lines) {
            val match = keyLine.matchEntire(line)
            val found = match?.groupValues?.get(1)?.lowercase()?.takeIf { it in keys }
            if (found != null) {
                key = found
                fields[found] = match.groupValues[2]
            } else if (key == "description") {
                fields[key] = fields[key].orEmpty() + "\n" + line
            }
        }
        return fields
    }

    private fun typeOf(text: String): ProductType? = when (text.trim().lowercase()) {
        "coins", "game coins", "coin" -> ProductType.GAME_COINS
        "gift card", "gift cards", "giftcard", "gift" -> ProductType.GIFT_CARDS
        "subscription", "subscriptions" -> ProductType.SUBSCRIPTIONS
        else -> null
    }

    /** True or false, or null when the words say neither. A missing line means in stock. */
    private fun stockOf(text: String?): Boolean? {
        val value = text?.trim()?.lowercase() ?: return true
        value.toLongOrNull()?.let { return it > 0 }
        return when {
            outWords.any { it in value } -> false
            inWords.any { it in value } -> true
            else -> null
        }
    }
}
