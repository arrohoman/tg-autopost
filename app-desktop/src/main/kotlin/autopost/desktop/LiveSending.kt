package autopost.desktop

import autopost.core.domain.BuildProfile
import autopost.core.domain.LivePolicy
import autopost.scheduler.ChatFacts
import autopost.scheduler.ChatPosting
import autopost.scheduler.ChatSendResult
import autopost.telegram.PostingResult
import autopost.telegram.TelegramPosting
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** The scheduler's view of one account's TDLib session (PLAN.md Sprint 11). */
class TelegramChatPosting(private val posting: TelegramPosting) : ChatPosting {
    override suspend fun facts(chatId: Long, now: Instant): ChatFacts? = posting.facts(chatId, now)?.let {
        ChatFacts(it.isMember, it.canSend, it.slowModeUntil, it.canSendPhotos)
    }

    override suspend fun typing(chatId: Long, on: Boolean) = posting.typing(chatId, on)

    override suspend fun send(chatId: Long, text: String, image: Path?): ChatSendResult = when (val r = posting.send(chatId, text, image)) {
        is PostingResult.Sent -> ChatSendResult.Sent(r.messageId.takeIf { it != 0L })
        is PostingResult.Failed -> ChatSendResult.Failed(r.code, r.message)
        PostingResult.NoAnswer -> ChatSendResult.NoAnswer
    }

    override suspend fun findSent(chatId: Long, text: String, since: Instant): Boolean? = posting.findSent(chatId, text, since)
}

/**
 * Whether this install may send for real at all (guardrail 12): only a release build, not with AUTOPOST_DRY_RUN=1, and
 * only once the first-run checklist passes. A dev build never goes live. The owner's Go live switch per destination comes
 * on top of this.
 */
class LiveGate(
    private val profile: BuildProfile,
    private val telegram: TelegramService?,
    /** The process environment (AUTOPOST_DRY_RUN); tests pass their own. */
    private val environment: () -> Map<String, String> = { System.getenv() },
    /** The first-run checklist (Sprint 14): posting for real stays off until every item passes. */
    private val checklistComplete: () -> Boolean = { false },
) {
    fun mayGoLive(): Boolean = buildMaySend() && checklistComplete()

    /**
     * Whether a message a person writes (an admin request, an inbox answer) may go out for real: a release build only
     * (guardrail 12, owner 2026-12-20). The setup checklist is about posting, so it does not hold these back.
     */
    fun buildMaySend(): Boolean = LivePolicy.mayGoLive(profile, environment())

    /** The same answer for every account: it depends on the build alone. */
    @Suppress("UnusedParameter") // The scheduler asks per account; the answer is the build's.
    fun mayGoLive(accountId: Long): Boolean = mayGoLive()

    fun sessionReady(accountId: Long): Boolean = telegram?.readySession(accountId) != null
}

/**
 * Notices an unexpected stop (PLAN.md Sprint 11): a marker file is written when the app starts and removed when it
 * closes normally, so a marker found at start means the last run ended without closing. The owner is told, and the
 * scheduler's own crash checks (sends left unanswered are looked up in the chat) take care of the posts.
 */
class RunMarker(private val file: Path) {
    /** True when the last run did not close normally. Writes the marker for this run. */
    fun startAndCheck(): Boolean {
        val unclean = Files.exists(file)
        runCatching {
            Files.createDirectories(file.parent)
            Files.writeString(file, Instant.now().toString())
        }
        return unclean
    }

    fun cleanExit() {
        runCatching { Files.deleteIfExists(file) }
    }
}
