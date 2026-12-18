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

/** What a draft is checked against. */
data class DraftContext(val linksAllowed: Boolean, val avoidWords: List<String> = emptyList())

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
    private val typedLink = Regex(
        """(?i)\b(?:https?://\S+|www\.\S+|t\.me/\S+|telegram\.me/\S+|[a-z0-9-]+\.(?:com|net|org|io|me|shop|store)\b\S*)""" +
            """|(?<![\w.])@[A-Za-z0-9_]{4,}""",
    )
    private val falseClaims = listOf(
        "official", "authorized", "authorised", "guaranteed", "guarantee", "limited time", "only today", "today only",
        "last chance", "hurry", "few left", "almost gone", "selling out", "while stocks last", "100%", "best price",
        "lowest price", "cheapest", "free",
    )

    fun check(text: String, backTranslation: String, context: DraftContext): List<DraftProblem> = buildList {
        val names = placeholder.findAll(text).map { it.groupValues[1] }.toList()
        val words = text.replace(placeholder, " ")
        val typed = PriceRules.typedPrices(words) + PriceRules.typedPrices(backTranslation.replace(placeholder, " "))
        if (typed.isNotEmpty()) add(DraftProblem.TypedPrice(typed.distinct()))
        if ("price" !in names) add(DraftProblem.NoPricePlaceholder)
        names.filter { it !in PLACEHOLDERS }.distinct().takeIf { it.isNotEmpty() }?.let { add(DraftProblem.UnknownPlaceholder(it)) }
        val links = typedLink.findAll(words).map { it.value }.toList()
        if (links.isNotEmpty()) add(DraftProblem.TypedLink(links))
        if (!context.linksAllowed && names.any { it in LINK_PLACEHOLDERS }) add(DraftProblem.LinkNotAllowed)
        if (context.linksAllowed && "link" !in names) add(DraftProblem.NoLinkPlaceholder)
        val lowerBack = backTranslation.lowercase()
        falseClaims.filter { Regex("""(?<![a-z])${Regex.escape(it)}(?![a-z])""").containsMatchIn(lowerBack) }
            .takeIf { it.isNotEmpty() }?.let { add(DraftProblem.FalseClaim(it)) }
        val lowerText = text.lowercase()
        context.avoidWords.filter { it.isNotBlank() && it.lowercase() in lowerText }.takeIf { it.isNotEmpty() }
            ?.let { add(DraftProblem.AvoidedWord(it)) }
        if (text.length > MAX_LENGTH) add(DraftProblem.TooLong(text.length, MAX_LENGTH))
        if (backTranslation.isBlank()) add(DraftProblem.NoBackTranslation)
    }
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
