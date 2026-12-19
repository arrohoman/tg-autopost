package autopost.core.domain

import java.time.Duration
import java.time.Instant

/** What Telegram says about one of our posts now (PLAN.md Sprint 13). [views] is null where Telegram does not count them. */
data class MessageFacts(val views: Int?, val reactions: Int, val replies: Int, val autoDelete: Boolean)

/** A live post the app sent, with its Telegram message. */
data class SentMessage(
    val postId: Long,
    val accountId: Long,
    val destinationId: Long,
    val chatId: Long,
    val messageId: Long,
    val sentAt: Instant,
)

/** A post's latest numbers. [deletedAt] is set only for a permanent delete that was not an auto-delete. */
data class PostMetrics(
    val postId: Long,
    val views: Int?,
    val reactions: Int,
    val replies: Int,
    val deletedAt: Instant?,
    val checkedAt: Instant,
)

/** What one read of a message means for its metrics. */
sealed interface MetricRead {
    data class Seen(val facts: MessageFacts) : MetricRead

    /** Gone from the chat. Counted as a deletion only if it was not set to delete itself. */
    data object Gone : MetricRead
}

/** One request's answer: what each message said, a wait Telegram asked for, or nothing (the chat cannot be read now). */
sealed interface ChatRead {
    data class Read(val messages: Map<Long, MetricRead>) : ChatRead

    data class Wait(val seconds: Long) : ChatRead

    data object Unavailable : ChatRead
}

/**
 * Rechecking results (PLAN.md Sprint 13), paced so it never makes Telegram ask to wait: only posts sent in the last
 * [WINDOW], one account at a time, at most [BATCH] messages of one chat per request, and [GAP] between requests of one
 * account. A flood wait stops the whole recheck for that account and is obeyed in full (guardrail 3).
 */
object MetricsPacing {
    val WINDOW: Duration = Duration.ofDays(7)
    const val BATCH: Int = 50
    val GAP: Duration = Duration.ofSeconds(3)

    /** How often the results are read again while the app runs. */
    val EVERY: Duration = Duration.ofHours(6)

    /** The posts to read, grouped by account, each account's split into requests of one chat and at most [BATCH] messages. */
    fun batches(sent: List<SentMessage>, deleted: Set<Long>, now: Instant): Map<Long, List<List<SentMessage>>> =
        sent.filter { it.postId !in deleted && !it.sentAt.isBefore(now.minus(WINDOW)) }
            .groupBy { it.accountId }
            .mapValues { (_, mine) -> mine.groupBy { it.chatId }.values.flatMap { it.sortedBy { m -> m.messageId }.chunked(BATCH) } }

    /** The new numbers for a post after a read. A message that was set to delete itself and is gone is not a deletion. */
    fun update(previous: PostMetrics?, postId: Long, read: MetricRead, autoDeleteKnown: Boolean, now: Instant): PostMetrics = when (read) {
        is MetricRead.Seen -> PostMetrics(postId, read.facts.views, read.facts.reactions, read.facts.replies, null, now)
        MetricRead.Gone -> {
            val base = previous ?: PostMetrics(postId, null, 0, 0, null, now)
            base.copy(deletedAt = base.deletedAt ?: now.takeUnless { autoDeleteKnown }, checkedAt = now)
        }
    }
}

/**
 * The deletion-rate flag (PLAN.md Sprint 13): a group where admins removed at least [RATE_PERCENT]% of our posts in the
 * last [WINDOW], with at least [MIN_SENT] live posts sent there, is flagged for a person to look at. A post deleted within
 * [FAST_DELETE] of going out is also a health event for the account (Sprint 3).
 */
object DeletionRate {
    val WINDOW: Duration = Duration.ofDays(30)
    const val MIN_SENT: Int = 5
    const val RATE_PERCENT: Int = 20
    val FAST_DELETE: Duration = Duration.ofDays(1)

    fun flagged(sent: Int, deleted: Int): Boolean = sent >= MIN_SENT && deleted * PERCENT >= sent * RATE_PERCENT

    fun isFast(sentAt: Instant, deletedAt: Instant): Boolean = Duration.between(sentAt, deletedAt) <= FAST_DELETE

    private const val PERCENT = 100
}

/** Where an inquiry came from. */
enum class InquiryKind { REPLY, DIRECT }

/** How a person closed an inquiry. */
enum class InquiryOutcome { SOLD, NO_SALE, SPAM }

/**
 * Which incoming messages become inquiries (PLAN.md Sprint 13): a reply to one of our own posts, or a private message from
 * a person. Telegram's service account (login codes) and bots never do, and nothing else is kept (guardrail 10: buyer
 * messages stay on this PC and are deleted with the contact on request).
 */
object InboxRules {
    /** Telegram's service notifications account: it sends login codes. Never read into the inbox. */
    const val TELEGRAM_SERVICE_USER: Long = 777_000L

    fun kindOf(isPrivate: Boolean, fromUserId: Long?, fromBot: Boolean, repliesToOurPost: Boolean, outgoing: Boolean): InquiryKind? = when {
        outgoing || fromUserId == null || fromBot || fromUserId == TELEGRAM_SERVICE_USER -> null
        repliesToOurPost -> InquiryKind.REPLY
        isPrivate -> InquiryKind.DIRECT
        else -> null
    }
}
