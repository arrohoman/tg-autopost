package autopost.pipeline

import autopost.core.domain.Money
import autopost.core.domain.ProductType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelPostParserTest {
    private fun product(text: String) = ChannelPostParser.parse(7, text) as ChannelPostParser.Parsed.Product

    private fun invalid(text: String) = (ChannelPostParser.parse(7, text) as ChannelPostParser.Parsed.Invalid).reason

    @Test
    fun `a full post is read`() {
        val p = product(
            """
            #product
            Title: Game Coins 500
            Type: coins
            Price: 4.99 USD
            Stock: in stock
            Link: https://shop.example/coins-500
            Description: 500 coins, delivered at once.
            """.trimIndent(),
        )
        assertEquals("msg:7", p.listing.externalId)
        assertEquals("Game Coins 500", p.listing.title)
        assertEquals(Money(499, "USD"), p.listing.price)
        assertTrue(p.listing.inStock)
        assertEquals("https://shop.example/coins-500", p.listing.link)
        assertEquals("500 coins, delivered at once.", p.listing.description)
        assertEquals(ProductType.GAME_COINS, p.productType)
    }

    @Test
    fun `only title and price are required, keys ignore case, spaces and Windows line ends`() {
        val p = product("#Product  \r\ntitle : Gift Card 25\r\nPRICE: \$25\r\n")
        assertEquals("Gift Card 25", p.listing.title)
        assertEquals(Money(2500, "USD"), p.listing.price)
        assertTrue(p.listing.inStock)
        assertNull(p.productType)
    }

    @Test
    fun `a description may run over several lines`() {
        val p = product("#product\nTitle: A\nPrice: 1 USD\nDescription: line one\nline two\n\nline four")
        assertEquals("line one\nline two\n\nline four", p.listing.description)
    }

    @Test
    fun `stock words and numbers`() {
        fun stock(value: String) = product("#product\nTitle: A\nPrice: 1 USD\nStock: $value").listing.inStock
        assertTrue(stock("12"))
        assertTrue(stock("Available"))
        assertEquals(false, stock("0"))
        assertEquals(false, stock("Sold out"))
        assertEquals(false, stock("OUT OF STOCK"))
        assertTrue(invalid("#product\nTitle: A\nPrice: 1 USD\nStock: maybe").contains("stock"))
    }

    @Test
    fun `types`() {
        fun type(value: String) = product("#product\nTitle: A\nPrice: 1 USD\nType: $value").productType
        assertEquals(ProductType.GIFT_CARDS, type("Gift card"))
        assertEquals(ProductType.SUBSCRIPTIONS, type("subscription"))
        assertEquals(ProductType.GAME_COINS, type("Game coins"))
        assertTrue(invalid("#product\nTitle: A\nPrice: 1 USD\nType: crypto").contains("type"))
    }

    @Test
    fun `chatter and posts without the marker are not product posts`() {
        listOf(
            "",
            "Hello everyone!",
            "Title: Coins\nPrice: 1 USD",
            "Sale today #product",
            "text\n#product\nTitle: A\nPrice: 1 USD",
        ).forEach {
            assertEquals(ChannelPostParser.Parsed.NotAProductPost, ChannelPostParser.parse(1, it), it)
        }
    }

    @Test
    fun `a marked post that cannot be used says why`() {
        assertTrue(invalid("#product\nPrice: 1 USD").contains("Title"))
        assertTrue(invalid("#product\nTitle: A").contains("Price"))
        assertTrue(invalid("#product\nTitle: A\nPrice: soon").contains("number with a currency"))
        assertTrue(invalid("#product\nTitle: A\nPrice: 4.99").contains("currency"))
        assertIs<ChannelPostParser.Parsed.Invalid>(ChannelPostParser.parse(1, "#product"))
    }

    @Test
    fun `unknown lines are ignored`() {
        val p = product("#product\nTitle: A\nPrice: 1 USD\nWarranty: none\nnote without a colon")
        assertEquals("A", p.listing.title)
        assertEquals("", p.listing.description)
    }
}
