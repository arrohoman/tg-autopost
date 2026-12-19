package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.DeletionRate
import autopost.core.domain.HealthEventType
import autopost.core.domain.MetricRead
import autopost.core.domain.MetricsPacing
import autopost.core.domain.PostMetrics
import autopost.core.domain.SentMessage
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** One live post's results, for the dashboard and the campaigns page. */
data class PostResult(
    val postId: Long,
    val destinationId: Long,
    val accountId: Long,
    val productId: Long,
    val sentAt: Instant,
    val views: Int?,
    val reactions: Int,
    val replies: Int,
    val deletedAt: Instant?,
)

/** A group's results over a window: sent, deleted, and whether the deletion rate is flagged. */
data class GroupResults(val destinationId: Long, val sent: Int, val deleted: Int, val views: Int, val flagged: Boolean)

/**
 * Results of live posts (PLAN.md Sprint 13): the Telegram message each became, its latest numbers, and member counts. A
 * deletion within a day of sending is an account health event (Sprint 3), recorded once.
 */
class MetricsRepository(
    private val db: AutopostDatabase,
    private val clock: Clock,
    private val audit: AuditLog,
    private val health: AccountHealthRepository,
) {
    private val q get() = db.metricsQueries

    /** Live posts sent in the last 7 days that are not known to be deleted. */
    fun toRecheck(): Pair<List<SentMessage>, Set<Long>> = DbLock.run {
        val since = clock.instant().minus(MetricsPacing.WINDOW).toEpochMilli()
        val sent = q.sentSince(since).executeAsList().mapNotNull { r ->
            val at = r.sent_at_ms ?: return@mapNotNull null
            SentMessage(r.post_id, r.account_id, r.destination_id, r.chat_id, r.message_id, Instant.ofEpochMilli(at))
        }
        sent to q.deletedPostIds().executeAsList().toSet()
    }

    fun isOurMessage(chatId: Long, messageId: Long): Long? = DbLock.run { q.isOurMessage(chatId, messageId).executeAsOneOrNull() }

    /** Saves what one read found. A message set to delete itself is remembered, so its going is not a deletion. */
    fun record(message: SentMessage, read: MetricRead): PostMetrics = DbLock.run {
        db.transactionWithResult {
            if (read is MetricRead.Seen && read.facts.autoDelete) q.setAutoDelete(message.postId)
            val autoDelete = read is MetricRead.Seen && read.facts.autoDelete || autoDeleteKnownInside(message.postId)
            val previous = metricOf(message.postId)
            val next = MetricsPacing.update(previous, message.postId, read, autoDelete, clock.instant())
            q.saveMetric(
                next.postId,
                next.views?.toLong(),
                next.reactions.toLong(),
                next.replies.toLong(),
                next.deletedAt?.toEpochMilli(),
                next.checkedAt.toEpochMilli(),
            )
            val newlyDeleted = previous?.deletedAt == null && next.deletedAt != null
            if (newlyDeleted) {
                audit.append("metrics", "post.deleted_in_group", "post:${message.postId}", "community:${message.destinationId}")
                if (DeletionRate.isFast(message.sentAt, checkNotNull(next.deletedAt))) {
                    health.record(message.accountId, HealthEventType.ADMIN_DELETION, "post ${message.postId}", "metrics")
                }
            }
            next
        }
    }

    fun metricOf(postId: Long): PostMetrics? = DbLock.run {
        q.metricFor(postId).executeAsOneOrNull()?.let {
            PostMetrics(
                it.post_id,
                it.views?.toInt(),
                it.reactions.toInt(),
                it.replies.toInt(),
                it.deleted_at_ms?.let(Instant::ofEpochMilli),
                Instant.ofEpochMilli(it.checked_at_ms),
            )
        }
    }

    /** Every live post sent since [since], with its latest numbers (none yet if never read). */
    fun results(since: Instant): List<PostResult> = DbLock.run {
        q.metricsSince(since.toEpochMilli()).executeAsList().mapNotNull { r ->
            val at = r.sent_at_ms ?: return@mapNotNull null
            PostResult(
                r.id, r.destination_id, r.account_id, r.product_id, Instant.ofEpochMilli(at), r.views?.toInt(),
                r.reactions?.toInt() ?: 0, r.replies?.toInt() ?: 0, r.deleted_at_ms?.let(Instant::ofEpochMilli),
            )
        }
    }

    /** Each group's results over the deletion-rate window, flagged where admins remove too many of our posts. */
    fun groups(): List<GroupResults> = results(clock.instant().minus(DeletionRate.WINDOW)).groupBy { it.destinationId }.map { (id, list) ->
        val deleted = list.count { it.deletedAt != null }
        GroupResults(id, list.size, deleted, list.sumOf { it.views ?: 0 }, DeletionRate.flagged(list.size, deleted))
    }

    /** Today's member count for a group (a UTC day); one number a day is kept. */
    fun saveMembers(communityId: Long, members: Int): Unit = DbLock.run {
        q.saveMemberCount(communityId, LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).toString(), members.toLong())
    }

    /** The latest [days] member counts, newest first. */
    fun members(communityId: Long, days: Long = 8): List<Pair<LocalDate, Int>> = DbLock.run {
        q.memberCounts(communityId, days).executeAsList().map { LocalDate.parse(it.day) to it.members.toInt() }
    }

    private fun autoDeleteKnownInside(postId: Long): Boolean = q.autoDeleteFor(postId).executeAsOneOrNull() == 1L
}
