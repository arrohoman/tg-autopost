package autopost.approvalbot

import autopost.core.domain.BotButton
import autopost.core.domain.LaunchLanguages
import autopost.core.domain.Platform
import autopost.core.domain.PreviewRules
import autopost.core.domain.RejectReason
import autopost.pipeline.Preview
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.ResourceBundle

/** The bot's words, read from `bot.properties` (CLAUDE.md: strings shown to people go through resources). */
object BotStrings {
    private val bundle: ResourceBundle = ResourceBundle.getBundle("bot")

    operator fun get(key: String): String = bundle.getString(key)

    fun format(key: String, vararg args: Any): String = get(key).format(*args)
}

/** The buttons the bot sends. Only buttons the person's role allows are shown; every press is checked again anyway. */
object BotKeys {
    fun forPost(postId: Long, hash: String, approve: Boolean, reject: Boolean, edit: Boolean): List<List<BotKey>> {
        val row = buildList {
            if (approve) add(BotKey(BotStrings["key.approve"], BotButton.encode(BotButton.Approve(postId, hash))))
            if (reject) add(BotKey(BotStrings["key.reject"], BotButton.encode(BotButton.Reject(postId, hash))))
            if (edit) add(BotKey(BotStrings["key.edit"], BotButton.encode(BotButton.Edit(postId, hash))))
        }
        return if (row.isEmpty()) emptyList() else listOf(row)
    }

    fun reasons(postId: Long, hash: String): List<List<BotKey>> = RejectReason.entries.map { r ->
        listOf(BotKey(BotStrings["reason.${r.name}"], BotButton.encode(BotButton.RejectBecause(postId, hash, r))))
    }

    fun forProduct(productId: Long, day: Long, archive: Boolean): List<List<BotKey>> = listOf(
        buildList {
            add(BotKey(BotStrings["key.keep"], BotButton.encode(BotButton.KeepPosting(productId, day))))
            add(BotKey(BotStrings["key.pause"], BotButton.encode(BotButton.PauseProduct(productId, day))))
            if (archive) add(BotKey(BotStrings["key.archive"], BotButton.encode(BotButton.ArchiveProduct(productId, day))))
        },
    )
}

/** How a preview reads in a chat. Plain text only. */
object BotTexts {
    /** The bot's own caption limit for a photo. */
    const val BOT_CAPTION_LIMIT: Int = 1024
    const val MESSAGE_LIMIT: Int = 4000

    fun telegramText(p: Preview): String = p.platforms.first { it.platform == Platform.TELEGRAM }.text.take(MESSAGE_LIMIT)

    /** A caption that is too long is cut here with a note; approval is blocked for it anyway (see the warnings). */
    fun caption(text: String): String = if (text.length <= BOT_CAPTION_LIMIT) text else text.take(BOT_CAPTION_LIMIT - 1) + "…"

    /** The details under the preview: product, language, back-translation, warnings, other platforms and the checks. */
    fun details(p: Preview): String = buildString {
        appendLine(BotStrings.format("preview.title", p.product.title, LaunchLanguages.byCode(p.post.language)?.name ?: p.post.language))
        appendLine(BotStrings.format("preview.writer", p.text.writer))
        appendLine()
        appendLine(BotStrings["preview.english"])
        appendLine(p.text.backTranslation)
        if (p.warnings.isNotEmpty()) {
            appendLine()
            p.warnings.forEach { w -> appendLine((if (w.blocks) "⛔ " else "⚠ ") + BotStrings["warning.${w.name}"]) }
        }
        appendLine()
        p.platforms.filter { it.platform != Platform.TELEGRAM }.forEach { pl ->
            appendLine(
                BotStrings.format(
                    "preview.platform",
                    BotStrings["platform.${pl.platform.name}"],
                    pl.length,
                    pl.limit ?: PreviewRules.FACEBOOK_SEE_MORE_CHARS,
                ),
            )
        }
        append(
            BotStrings.format(
                "preview.checks",
                p.lastCheckedAt?.let { TIME.format(it.atOffset(ZoneOffset.UTC)) } ?: BotStrings["preview.never"],
                p.failedLoads,
                p.notFoundLoads,
            ),
        )
    }.take(MESSAGE_LIMIT)

    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
}
