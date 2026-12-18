package autopost.core.domain

import autopost.core.domain.kit.tableProblems
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PostTextsTest {
    private val noLinks = DraftContext(linksAllowed = false)
    private val links = DraftContext(linksAllowed = true)
    private val good = "Top up 500 Diamonds for {price}. Message us to buy."
    private val goodBack = "Top up 500 Diamonds for {price}. Message us to buy."

    private fun problems(text: String = good, back: String = goodBack, context: DraftContext = noLinks) =
        DraftCheck.check(text, back, context)

    @Test
    fun `a clean draft passes`() {
        assertEquals(emptyList(), problems())
        assertEquals(emptyList(), problems("Diamantes por {price}. Compra aquí: {link}", "Diamonds for {price}. Buy here: {link}", links))
    }

    @Test
    fun `a typed price is refused in the words and in the back-translation, in any script`() {
        listOf(
            "Only \$4.99 today", "Solo 4,99 USD", "Chỉ 100.000₫", "Giá 100 nghìn đồng", "只要 30元", "只要30块", "Всего 300 руб",
            "Bei 500 KSh", "R 99 only", "50 درهم فقط", "৳৫০০ only", "12.99 dollars", "100 pesos",
        ).forEach {
            assertTrue(problems("$it {price}").any { p -> p is DraftProblem.TypedPrice }, "not caught: $it")
        }
        assertIs<DraftProblem.TypedPrice>(problems(back = "Diamonds for \$4.99").first())
    }

    @Test
    fun `the price placeholder is required and unknown placeholders are refused`() {
        assertTrue(DraftProblem.NoPricePlaceholder in problems("Top up 500 Diamonds now. Message us."))
        assertTrue(problems("{price} {discount}").any { it is DraftProblem.UnknownPlaceholder })
    }

    @Test
    fun `links follow the admin's word and are never typed`() {
        assertTrue(DraftProblem.LinkNotAllowed in problems("Buy for {price}: {link}"))
        assertTrue(DraftProblem.LinkNotAllowed in problems("Buy for {price}. Support: {support}"))
        assertEquals(emptyList(), problems("**Coins** for {price}\nOrder now:\n{link}\nSupport:\n{support}", context = links))
        assertTrue(DraftProblem.NoLinkPlaceholder in problems(context = links))
        listOf("https://shop.example/x", "www.shop.example", "t.me/shopbot", "@ShopSupport", "shop.com").forEach {
            assertTrue(problems("Buy for {price} at $it").any { p -> p is DraftProblem.TypedLink }, it)
        }
        assertTrue(problems("Email us@ never").none { it is DraftProblem.TypedLink })
    }

    @Test
    fun `false claims are found in the English back-translation`() {
        listOf("Official top-up", "Hurry, only today!", "Last chance", "Guaranteed delivery", "Few left", "Best price in town").forEach {
            assertTrue(problems(back = "$it for {price}").any { p -> p is DraftProblem.FalseClaim }, it)
        }
        assertTrue(problems(back = "An unofficial reseller of codes, for {price}").none { it is DraftProblem.FalseClaim })
        assertTrue(problems(back = "Freedom pass for {price}").none { it is DraftProblem.FalseClaim }) // "free" only as a word
    }

    @Test
    fun `glossary words to avoid, length and a missing back-translation`() {
        assertTrue(problems(context = DraftContext(false, listOf("diamonds"))).any { it is DraftProblem.AvoidedWord })
        assertIs<DraftProblem.TooLong>(problems("{price} " + "x".repeat(DraftCheck.MAX_LENGTH)).single())
        assertTrue(DraftProblem.NoBackTranslation in problems(back = " "))
    }

    @Test
    fun `the post text table is sound`() {
        assertEquals(emptyList(), PostTextStates.machine.tableProblems())
        assertTrue(PostTextStates.machine.canMove(PostTextState.DRAFT, PostTextState.APPROVED))
        assertFalse(PostTextStates.machine.canMove(PostTextState.APPROVED, PostTextState.DRAFT)) // a change is a new version
        assertFalse(PostTextStates.machine.canMove(PostTextState.REJECTED, PostTextState.APPROVED))
        assertEquals(setOf(PostTextState.RETIRED), PostTextStates.machine.finalStates)
    }

    // ---- language

    private fun totals(vararg counts: Pair<String, Int>, unclear: Int = 0) = LanguageTotals(counts.toMap(), unclear)

    @Test
    fun `the admin's language always wins`(): Unit =
        assertEquals(LanguageDecision.Decided("ar", LanguageSource.ADMIN), LanguageRules.decide(totals("es" to 200), "ar"))

    @Test
    fun `60 percent or more of the sampled messages decides`() {
        assertEquals(LanguageDecision.Decided("es", LanguageSource.DETECTED), LanguageRules.decide(totals("es" to 120, "en" to 80), null))
        val split = LanguageRules.decide(totals("es" to 110, "pt" to 90), null)
        assertEquals(LanguageDecision.AskOwner(AskReason.NO_MAJORITY, listOf("es", "pt")), split)
    }

    @Test
    fun `Tagalog counts as Filipino`(): Unit =
        assertEquals(LanguageDecision.Decided("fil", LanguageSource.DETECTED), LanguageRules.decide(totals("tl" to 150, "en" to 50), null))

    @Test
    fun `too few messages, mostly unclear messages or a language not launched ask the owner`() {
        assertEquals(AskReason.TOO_FEW_MESSAGES, (LanguageRules.decide(totals("es" to 10), null) as LanguageDecision.AskOwner).reason)
        assertEquals(
            AskReason.MOSTLY_UNCLEAR,
            (LanguageRules.decide(totals("zu" to 60, unclear = 140), null) as LanguageDecision.AskOwner).reason,
        )
        assertEquals(
            AskReason.NOT_A_LAUNCH_LANGUAGE,
            (LanguageRules.decide(totals("bn" to 180, "en" to 20), null) as LanguageDecision.AskOwner).reason,
        )
    }

    @Test
    fun `a group is checked again each month`() {
        val t0 = Instant.parse("2026-12-19T10:00:00Z")
        assertTrue(LanguageRules.recheckDue(null, t0))
        assertFalse(LanguageRules.recheckDue(t0, t0.plus(Duration.ofDays(29))))
        assertTrue(LanguageRules.recheckDue(t0, t0.plus(Duration.ofDays(30))))
    }
}
