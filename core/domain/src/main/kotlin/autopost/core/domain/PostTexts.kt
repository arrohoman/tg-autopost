package autopost.core.domain

import autopost.core.domain.kit.PriceRules
import autopost.core.domain.kit.StateMachine
import java.time.Duration
import java.time.Instant

/** Where a post text stands (PLAN.md Sprint 7). An approved text is never edited: a change is a new version. */
enum class PostTextState { DRAFT, APPROVED, REJECTED, RETIRED }

object PostTextStates {
    val machine: StateMachine<PostTextState> = StateMachine.table(PostTextState.entries) {
        allow(PostTextState.DRAFT, PostTextState.APPROVED, because = "a person whose role covers it approved the words (guardrail 8)")
        allow(PostTextState.DRAFT, PostTextState.REJECTED, because = "a person rejected the words")
        allow(
            listOf(PostTextState.DRAFT, PostTextState.APPROVED, PostTextState.REJECTED),
            PostTextState.RETIRED,
            because = "the product's words changed (a new content hash), so this text is out of date",
        )
    }

    /** A rejected text can be redrafted this many times; after that a person edits it by hand. */
    const val MAX_REDRAFTS = 3
}

/** What the words of a draft must not do, and why. */
sealed interface DraftProblem {
    /** A price typed into the words. Prices are the {price} placeholder, filled at send time in US dollars. */
    data class TypedPrice(val found: List<String>) : DraftProblem

    data object NoPricePlaceholder : DraftProblem

    /** {price} more than once: the price is stated once. */
    data class PriceMoreThanOnce(val count: Int) : DraftProblem

    /** Stray braces ("{{price}}", "{ price }") would reach the group as typed. */
    data object BrokenPlaceholder : DraftProblem

    data class UnknownPlaceholder(val names: List<String>) : DraftProblem

    /** The admin did not allow links, and the words carry {link} or {support}. */
    data object LinkNotAllowed : DraftProblem

    /** Links are allowed and how to buy needs {link}; it is missing. */
    data object NoLinkPlaceholder : DraftProblem

    /** A web address, t.me link or @name typed into the words. Links are {link}, filled at send time. */
    data class TypedLink(val found: List<String>) : DraftProblem

    /** A false claim, found in the English back-translation (guardrail 14). */
    data class FalseClaim(val found: List<String>) : DraftProblem

    /** A word the language's glossary says to avoid. */
    data class AvoidedWord(val found: List<String>) : DraftProblem

    data class TooLong(val length: Int, val limit: Int) : DraftProblem

    data object NoBackTranslation : DraftProblem
}

/**
 * What a draft is checked against. [protectedTerms] are names kept as they are (the product's title, the glossary's
 * keep terms): "Free Fire" is a game, not a false claim, and "R6 Credits" is not a price in rand. A term is protected only
 * if it types no price or link itself. [language] turns on price forms only one market uses ("50k" in Vietnamese).
 */
data class DraftContext(
    val linksAllowed: Boolean,
    val avoidWords: List<String> = emptyList(),
    val protectedTerms: List<String> = emptyList(),
    val language: String = "",
)

/**
 * Checks a draft's words before a person ever sees them (PLAN.md Sprint 7 acceptance: no prices in model output). The
 * same check runs on words a person typed by hand.
 */
object DraftCheck {
    val PLACEHOLDERS: Set<String> = setOf("price", "link", "support", "stock")

    /** The shop's order and support links, filled at send time in English. Only where the admin allows links. */
    val LINK_PLACEHOLDERS: Set<String> = setOf("link", "support")

    /** Telegram's caption limit is 1024; the price, stock and link added at send time need room. */
    const val MAX_LENGTH = 900

    private val placeholder = Regex("""\{([A-Za-z_]+)\}""")

    // Top-level domains a shop or chat link is likely to use, the launch markets' own included. Any other domain is
    // caught when a path follows it ("x.abc/…").
    private const val TLDS =
        "com|net|org|io|me|co|app|dev|xyz|shop|store|site|online|link|gg|ly|to|info|biz|pro|top|club|vip|cc|tv|ai|asia|" +
            "vn|ph|br|mx|es|pt|fr|ru|cn|ae|sa|eg|ma|za|ke|tz|ng|in|pk|bd|uk|us|de|eu|id|my|th|sg"
    private val typedLink = Regex(
        """(?i)(?:\b(?:https?|tg)://\S+|\bwww\.\S+|\b(?:t|telegram)\.(?:me|dog)/\S*""" +
            """|\b[a-z0-9][a-z0-9-]*(?:\.[a-z0-9-]+)*\.(?:$TLDS)(?![a-z0-9-])(?:/\S*)?""" +
            """|\b[a-z0-9][a-z0-9-]*(?:\.[a-z0-9-]+)*\.[a-z]{2,24}/\S*)""" +
            """|(?<![\w.])@ ?[A-Za-z][A-Za-z0-9_]{3,}""",
    )
    private val falseClaims = listOf(
        "official", "authorized", "authorised", "guaranteed", "guarantee", "limited time", "only today", "today only",
        "last chance", "hurry", "few left", "almost gone", "selling out", "while stocks last", "100%", "best price",
        "lowest price", "cheapest", "free",
    )

    /** Links and @names in [text]: words drawn on an image count as links too (Sprint 10). */
    fun typedLinks(text: String): List<String> = typedLink.findAll(normal(text)).map { it.value }.toList()

    fun check(text: String, backTranslation: String, context: DraftContext): List<DraftProblem> = buildList {
        val shown = normal(text)
        val back = normal(backTranslation)
        val names = placeholder.findAll(shown).map { it.groupValues[1] }.toList()
        val terms = usableTerms(context)
        val words = mask(shown.replace(placeholder, " "), terms)
        val backWords = mask(back.replace(placeholder, " "), terms)
        addAll(priceProblems(words, backWords, names, context.language))
        val links = typedLink.findAll(words).map { it.value }.toList() + typedLink.findAll(backWords).map { it.value }
        if (links.isNotEmpty()) add(DraftProblem.TypedLink(links.distinct()))
        if (!context.linksAllowed && names.any { it in LINK_PLACEHOLDERS }) add(DraftProblem.LinkNotAllowed)
        if (context.linksAllowed && "link" !in names) add(DraftProblem.NoLinkPlaceholder)
        val lowerBack = backWords.lowercase()
        falseClaims.filter { Regex("""(?<![\p{L}])${Regex.escape(it)}(?![\p{L}])""").containsMatchIn(lowerBack) }
            .takeIf { it.isNotEmpty() }?.let { add(DraftProblem.FalseClaim(it)) }
        val lowerText = shown.lowercase()
        context.avoidWords.filter { it.isNotBlank() && it.lowercase() in lowerText }.takeIf { it.isNotEmpty() }
            ?.let { add(DraftProblem.AvoidedWord(it)) }
        if (text.length > MAX_LENGTH) add(DraftProblem.TooLong(text.length, MAX_LENGTH))
        if (backTranslation.isBlank()) add(DraftProblem.NoBackTranslation)
    }

    private fun priceProblems(words: String, backWords: String, names: List<String>, language: String): List<DraftProblem> = buildList {
        val typed = PriceRules.typedPrices(words, language) + PriceRules.typedPrices(backWords)
        if (typed.isNotEmpty()) add(DraftProblem.TypedPrice(typed.distinct()))
        val prices = names.count { it == "price" }
        if (prices == 0) add(DraftProblem.NoPricePlaceholder)
        if (prices > 1) add(DraftProblem.PriceMoreThanOnce(prices))
        if ('{' in words || '}' in words) add(DraftProblem.BrokenPlaceholder)
        names.filter { it !in PLACEHOLDERS }.distinct().takeIf { it.isNotEmpty() }?.let { add(DraftProblem.UnknownPlaceholder(it)) }
    }

    /** Full-width and other look-alike forms ("＄５", "＠shop") read as the plain ones. */
    private fun normal(value: String): String = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)

    /**
     * A name that types a price or a link itself is not protected: it would let that price or link through. The rand
     * rule is left out here, since "R6" in a game's name is exactly what the name protects.
     */
    private fun usableTerms(context: DraftContext): List<String> = context.protectedTerms.map(::normal).map { it.trim() }
        .filter { it.length >= MIN_TERM && PriceRules.typedPrices(it, NAME_CHECK).isEmpty() && !typedLink.containsMatchIn(it) }
        .sortedByDescending { it.length }

    private fun mask(value: String, terms: List<String>): String =
        terms.fold(value) { acc, term -> acc.replace(term, " ", ignoreCase = true) }

    private const val MIN_TERM = 2

    /** Not a language code: the general price forms only. */
    private const val NAME_CHECK = "name"
}

/** How a group's language was decided. The admin's word always wins (PLAN.md Sprint 7). */
enum class LanguageSource { ADMIN, DETECTED, OWNER }

sealed interface LanguageDecision {
    data class Decided(val language: String, val source: LanguageSource) : LanguageDecision

    /** No clear answer: the owner picks. [suggestions] are the top launch languages seen, most first. */
    data class AskOwner(val reason: AskReason, val suggestions: List<String>) : LanguageDecision
}

enum class AskReason { TOO_FEW_MESSAGES, MOSTLY_UNCLEAR, NO_MAJORITY, NOT_A_LAUNCH_LANGUAGE }

/** Totals from the helper: messages per ISO 639-1 code, and how many could not be told. Never any message text. */
data class LanguageTotals(val totals: Map<String, Int>, val undetermined: Int) {
    val sampled: Int get() = totals.values.sum() + undetermined
}

object LanguageRules {
    const val MAJORITY_PERCENT = 60
    const val MIN_MESSAGES = 20
    val RECHECK_EVERY: Duration = Duration.ofDays(30)
    private const val PERCENT = 100

    /** Lingua says "tl" for Tagalog, which the app posts as Filipino. */
    private val detectedAs = mapOf("tl" to "fil")

    fun decide(totals: LanguageTotals, adminLanguage: String?): LanguageDecision {
        if (adminLanguage != null) return LanguageDecision.Decided(adminLanguage, LanguageSource.ADMIN)
        val counts = totals.totals.entries.groupBy({ detectedAs[it.key] ?: it.key }, { it.value }).mapValues { it.value.sum() }
        val ranked = counts.entries.sortedByDescending { it.value }
        val launch = ranked.map { it.key }.filter { LaunchLanguages.byCode(it) != null }.take(2)
        val top = ranked.firstOrNull()
        return when {
            totals.sampled < MIN_MESSAGES -> LanguageDecision.AskOwner(AskReason.TOO_FEW_MESSAGES, launch)
            // Mostly unclear: for example a language written in another script (Bangla in English letters).
            totals.undetermined * 2 > totals.sampled -> LanguageDecision.AskOwner(AskReason.MOSTLY_UNCLEAR, launch)
            top == null || top.value * PERCENT < MAJORITY_PERCENT * totals.sampled ->
                LanguageDecision.AskOwner(AskReason.NO_MAJORITY, launch)
            LaunchLanguages.byCode(top.key) == null -> LanguageDecision.AskOwner(AskReason.NOT_A_LAUNCH_LANGUAGE, launch)
            else -> LanguageDecision.Decided(top.key, LanguageSource.DETECTED)
        }
    }

    fun recheckDue(lastChecked: Instant?, now: Instant): Boolean =
        lastChecked == null || Duration.between(lastChecked, now) >= RECHECK_EVERY
}
