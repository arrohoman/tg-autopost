package autopost.core.domain

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricsTest {
    private val now = Instant.parse("2026-12-21T12:00:00Z")

    private fun sent(postId: Long, account: Long = 1, chat: Long = -100, ago: Duration = Duration.ofDays(1)) =
        SentMessage(postId, account, chat, chat, postId * 10, now.minus(ago))

    @Test
    fun `only the last 7 days are read, per account, one chat and at most 50 messages per request`() {
        val posts = (1L..120L).map { sent(it) } + sent(500, chat = -200) + sent(501, account = 2) + sent(502, ago = Duration.ofDays(8))
        val batches = MetricsPacing.batches(posts, deleted = setOf(3L), now)
        assertEquals(setOf(1L, 2L), batches.keys)
        val mine = batches.getValue(1)
        assertTrue(mine.all { b -> b.size <= MetricsPacing.BATCH && b.map { it.chatId }.toSet().size == 1 })
        assertEquals(119 + 1, mine.sumOf { it.size }, "the deleted post and the old one are not read")
        assertEquals(4, mine.size)
    }

    @Test
    fun `a read updates the numbers, and only a gone post that was not set to delete itself is a deletion`() {
        val seen = MetricsPacing.update(null, 1, MetricRead.Seen(MessageFacts(120, 4, 2, false)), false, now)
        assertEquals(PostMetrics(1, 120, 4, 2, null, now), seen)
        val later = now.plusSeconds(3600)
        val gone = MetricsPacing.update(seen, 1, MetricRead.Gone, autoDeleteKnown = false, later)
        assertEquals(later, gone.deletedAt)
        assertEquals(120, gone.views, "the last numbers are kept")
        assertNull(MetricsPacing.update(seen, 1, MetricRead.Gone, autoDeleteKnown = true, later).deletedAt)
        // A deletion keeps its first time.
        assertEquals(later, MetricsPacing.update(gone, 1, MetricRead.Gone, false, later.plusSeconds(60)).deletedAt)
    }

    @Test
    fun `the pacing is never loosened`() {
        assertEquals(50, MetricsPacing.BATCH)
        assertEquals(Duration.ofSeconds(3), MetricsPacing.GAP)
        assertEquals(Duration.ofDays(7), MetricsPacing.WINDOW)
    }

    @Test
    fun `a group is flagged at 20 percent deletions with at least 5 posts`() {
        assertFalse(DeletionRate.flagged(sent = 4, deleted = 4))
        assertTrue(DeletionRate.flagged(sent = 5, deleted = 1))
        assertFalse(DeletionRate.flagged(sent = 10, deleted = 1))
        assertTrue(DeletionRate.flagged(sent = 10, deleted = 2))
        assertTrue(DeletionRate.isFast(now, now.plus(Duration.ofHours(23))))
        assertFalse(DeletionRate.isFast(now, now.plus(Duration.ofHours(25))))
    }

    @Test
    fun `only replies to our posts and private messages from people become inquiries`() {
        assertEquals(InquiryKind.REPLY, InboxRules.kindOf(isPrivate = false, 5, false, repliesToOurPost = true, outgoing = false))
        assertEquals(InquiryKind.DIRECT, InboxRules.kindOf(isPrivate = true, 5, false, repliesToOurPost = false, outgoing = false))
        assertNull(InboxRules.kindOf(isPrivate = false, 5, false, repliesToOurPost = false, outgoing = false), "other group talk")
        assertNull(InboxRules.kindOf(true, InboxRules.TELEGRAM_SERVICE_USER, false, false, false), "login codes, never")
        assertNull(InboxRules.kindOf(true, 9, fromBot = true, false, false))
        assertNull(InboxRules.kindOf(true, 5, false, false, outgoing = true))
        assertNull(InboxRules.kindOf(true, null, false, false, false), "a channel or anonymous sender")
    }
}
