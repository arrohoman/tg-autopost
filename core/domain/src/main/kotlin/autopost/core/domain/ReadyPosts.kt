package autopost.core.domain

import autopost.core.domain.kit.StateMachine

/**
 * A ready post freezes one version of the words and one version of the template (PLAN.md Sprint 8). Approval covers
 * both; the price and stock are filled at send time (guardrail 8). A change to either makes a new ready post, never an
 * edit, and the old one goes stale.
 */
enum class ReadyPostState { WAITING, APPROVED, REJECTED, STALE }

object ReadyPostStates {
    /** The first decision wins: an approved post is never rejected and a rejected one is never approved. */
    val machine: StateMachine<ReadyPostState> = StateMachine.table(ReadyPostState.entries) {
        allow(ReadyPostState.WAITING, ReadyPostState.APPROVED, ReadyPostState.REJECTED, because = "a person decided")
        allow(
            listOf(ReadyPostState.WAITING, ReadyPostState.APPROVED, ReadyPostState.REJECTED),
            ReadyPostState.STALE,
            because = "the words, the template or the product changed",
        )
    }

    /** What the frozen post is: its words, its template version and the product's words, so any change is a new hash. */
    fun contentHash(textId: Long, text: String, language: String, template: TemplateRef?, productContentHash: String): String =
        ImageKeys.sha256(
            listOf(
                "ready-v1",
                textId.toString(),
                text,
                language,
                template?.id.orEmpty(),
                template?.version?.toString().orEmpty(),
                template?.layoutHash.orEmpty(),
                productContentHash,
            ),
        )
}

/** The reason chip every reject carries (decision events for Phase 7). */
enum class RejectReason {
    WRONG_LANGUAGE,
    WRONG_TONE,
    FALSE_CLAIM,
    WRONG_PRODUCT_DETAILS,
    TOO_LONG,
    BAD_IMAGE,
    OTHER,
    ;

    /** A bad image says nothing against the words, so the words stay as they are. */
    val blamesWords: Boolean get() = this != BAD_IMAGE
}

/** What a decision event records. */
enum class DecisionKind { APPROVED, REJECTED, EDITED, REDRAFT_REQUESTED }

/** Where a post may be shown. Only Telegram sends in v1.0; the others are previews for v1.1. */
enum class Platform { TELEGRAM, X, FACEBOOK }

/** Something the preview panel shows. [blocks] warnings stop approval until they are fixed. */
enum class PreviewWarning(val blocks: Boolean = false) {
    /** The words with an image are longer than Telegram's caption limit. */
    CAPTION_TOO_LONG(blocks = true),

    /** Without an image, longer than Telegram's message limit. */
    MESSAGE_TOO_LONG(blocks = true),

    /** The words break a post text rule (a typed price or link, a false claim). */
    WORDS_BREAK_RULES(blocks = true),

    /** The words use {link} or {support}, and Settings has no link to fill it with. */
    LINK_NOT_SET(blocks = true),

    /** Over 280 characters: X would cut it (v1.1). */
    TOO_LONG_FOR_X,

    /** Facebook shows "See more" after this point (v1.1). */
    FACEBOOK_SEE_MORE,

    /** Links are allowed where this goes, but the words have no {link}. */
    NO_LINK,

    /** No template, or no image drawn yet. */
    NO_IMAGE,

    /** The image was drawn for another language. */
    IMAGE_LANGUAGE,

    /** The product's last checks failed, or it is not active. */
    CHECKS_FAILING,

    /** The template's own words have no version in this language: the image would be wrong (Sprint 10). */
    TEMPLATE_LANGUAGE(blocks = true),

    /** The image shows a link or an @name: it goes only to groups that allow links (Sprint 10). */
    IMAGE_SHOWS_LINK,
}

/** What the preview needs to know. [captionLimit] comes from TDLib's `message_caption_length_max` when connected. */
data class PreviewInput(
    val text: String,
    val language: String,
    val filled: Map<String, String>,
    val hasImage: Boolean,
    val imageLanguage: String?,
    val linksAllowed: Boolean,
    val ruleProblems: List<DraftProblem>,
    val checksFailing: Boolean,
    val captionLimit: Int = PreviewRules.TELEGRAM_CAPTION_LIMIT,
    /** False when the template's own words have no version in [language]. */
    val templateHasLanguage: Boolean = true,
    val imageShowsLink: Boolean = false,
)

/** One platform's view of the words, and how long they are there. */
data class PlatformPreview(val platform: Platform, val text: String, val length: Int, val limit: Int?)

object PreviewRules {
    /** Telegram's caption limit for accounts without Premium, used until TDLib says otherwise. */
    const val TELEGRAM_CAPTION_LIMIT: Int = 1024
    const val TELEGRAM_MESSAGE_LIMIT: Int = 4096
    const val X_LIMIT: Int = 280

    /** X counts every link as 23 characters. */
    const val X_LINK_LENGTH: Int = 23

    /** Facebook shows "See more" after about this many characters, or after [FACEBOOK_SEE_MORE_LINES] lines. */
    const val FACEBOOK_SEE_MORE_CHARS: Int = 477
    const val FACEBOOK_SEE_MORE_LINES: Int = 6

    private val placeholder = Regex("""\{([a-z]+)\}""")
    private val bold = Regex("""\*\*""")
    private val link = Regex("""https?://\S+|t\.me/\S+""")

    /** The words as they would go out: placeholders filled (a missing value stays visible) and bold marks taken out. */
    fun fill(text: String, values: Map<String, String>): String =
        placeholder.replace(text) { m -> values[m.groupValues[1]]?.takeIf { it.isNotBlank() } ?: m.value }.replace(bold, "")

    fun platforms(input: PreviewInput): List<PlatformPreview> {
        val shown = fill(input.text, input.filled)
        val telegramLimit = if (input.hasImage) input.captionLimit else TELEGRAM_MESSAGE_LIMIT
        val xLength = link.replace(shown, "x".repeat(X_LINK_LENGTH)).codePointCount()
        return listOf(
            PlatformPreview(Platform.TELEGRAM, shown, shown.length, telegramLimit),
            PlatformPreview(Platform.X, shown, xLength, X_LIMIT),
            PlatformPreview(Platform.FACEBOOK, shown, shown.codePointCount(), null),
        )
    }

    /** Every warning for the post, in a fixed order. */
    fun warnings(input: PreviewInput): List<PreviewWarning> = (lengthWarnings(input) + contentWarnings(input)).sortedBy { it.ordinal }

    /** How long the words are on each platform. Telegram counts UTF-16 code units, which String.length is. */
    private fun lengthWarnings(input: PreviewInput): List<PreviewWarning> = buildList {
        val shown = fill(input.text, input.filled)
        if (input.hasImage && shown.length > input.captionLimit) add(PreviewWarning.CAPTION_TOO_LONG)
        if (!input.hasImage && shown.length > TELEGRAM_MESSAGE_LIMIT) add(PreviewWarning.MESSAGE_TOO_LONG)
        if (link.replace(shown, "x".repeat(X_LINK_LENGTH)).codePointCount() > X_LIMIT) add(PreviewWarning.TOO_LONG_FOR_X)
        if (shown.codePointCount() > FACEBOOK_SEE_MORE_CHARS || shown.lines().size > FACEBOOK_SEE_MORE_LINES) {
            add(PreviewWarning.FACEBOOK_SEE_MORE)
        }
    }

    /** What the words, links, image and product checks say. */
    private fun contentWarnings(input: PreviewInput): List<PreviewWarning> = buildList {
        if (input.ruleProblems.isNotEmpty()) add(PreviewWarning.WORDS_BREAK_RULES)
        val used = placeholder.findAll(input.text).map { it.groupValues[1] }.toSet()
        if (used.any { it in setOf("link", "support") && input.filled[it].isNullOrBlank() }) add(PreviewWarning.LINK_NOT_SET)
        if (input.linksAllowed && "link" !in used) add(PreviewWarning.NO_LINK)
        if (input.checksFailing) add(PreviewWarning.CHECKS_FAILING)
        addAll(imageWarnings(input))
    }

    /** What the image says: none at all, the wrong language, words not written in it, or a link drawn on it. */
    private fun imageWarnings(input: PreviewInput): List<PreviewWarning> = when {
        !input.hasImage -> listOf(PreviewWarning.NO_IMAGE)
        else -> listOfNotNull(
            PreviewWarning.IMAGE_LANGUAGE.takeIf { input.imageLanguage != null && input.imageLanguage != input.language },
            PreviewWarning.TEMPLATE_LANGUAGE.takeIf { !input.templateHasLanguage },
            PreviewWarning.IMAGE_SHOWS_LINK.takeIf { input.imageShowsLink },
        )
    }

    fun blocksApproval(warnings: List<PreviewWarning>): Boolean = warnings.any { it.blocks }

    private fun String.codePointCount(): Int = codePointCount(0, length)
}
