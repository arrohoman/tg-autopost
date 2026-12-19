package autopost.scheduler

import autopost.core.data.DestinationRepository
import autopost.core.data.MetricsRepository
import autopost.core.data.PostRepository
import autopost.core.domain.ChatRead
import autopost.core.domain.MetricsPacing
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** One account's view of Telegram for reading results. The app adapts TDLib to this; tests use a fake. */
interface ResultsReader {
    /** The current state of [messageIds] in [chatId] (one request). */
    suspend fun read(chatId: Long, messageIds: List<Long>): ChatRead

    /** The group's member count now, or null if it cannot be read. A wait Telegram asks for comes back as [Wait]. */
    suspend fun members(chatId: Long): MembersRead
}

sealed interface MembersRead {
    data class Count(val members: Int) : MembersRead

    data class Wait(val seconds: Long) : MembersRead

    data object Unavailable : MembersRead
}

/** What one recheck did, for the log and tests. */
data class RecheckReport(val requests: Int, val updated: Int, val accountsStopped: Set<Long>)

/**
 * Reads the results of live posts again (PLAN.md Sprint 13): on start and every few hours, never by a person's press
 * alone. Paced by [MetricsPacing]: one account at a time, one chat and at most 50 messages per request, [MetricsPacing.GAP]
 * between an account's requests. A wait Telegram asks for stops that account's recheck and makes the whole account wait
 * in full, the scheduler too (guardrail 3). A waiting or paused account is not read at all. Each group's member count is
 * read once a UTC day, with the same pacing. It only reads: it never sends, joins or changes anything in Telegram.
 */
class ResultsChecker(
    private val metrics: MetricsRepository,
    private val posts: PostRepository,
    private val places: SchedulerPlaces,
    private val readerFor: (accountId: Long) -> ResultsReader?,
    private val clock: Clock,
    private val pause: suspend (millis: Long) -> Unit,
) {
    private val destinations: DestinationRepository get() = places.destinations

    suspend fun recheck(): RecheckReport {
        val now = clock.instant()
        val (sent, deleted) = metrics.toRecheck()
        val batches = MetricsPacing.batches(sent, deleted, now)
        val accounts = (batches.keys + destinations.list().map { it.accountId }).toSortedSet()
        var requests = 0
        var updated = 0
        val stopped = mutableSetOf<Long>()
        for (account in accounts) {
            val reader = readerFor(account)?.takeIf { mayRead(account) } ?: continue
            val members = destinations.list(account).filter { it.isMember }.map { it.chatId }.toSet()
            val pacer = Pacer()
            val run = AccountRun(account, reader, pacer)
            // A group the account left or was removed from cannot show our posts: they are not counted as deleted.
            updated += run.readMessages(batches[account].orEmpty().filter { it.first().chatId in members })
            if (!run.stopped) run.readMembers()
            requests += pacer.count
            if (run.stopped) stopped += account
        }
        return RecheckReport(requests, updated, stopped)
    }

    private fun mayRead(account: Long): Boolean {
        val waitUntil = posts.accountWaitUntil(account)
        return (waitUntil == null || !waitUntil.isAfter(clock.instant())) && !places.health.isPaused(account)
    }

    /** Keeps [MetricsPacing.GAP] between one account's requests. */
    private inner class Pacer {
        var count = 0
        private var last: Instant? = null

        /** Waits out the gap; false when the account may no longer be read (a wait or a pause began meanwhile). */
        suspend fun next(account: Long): Boolean {
            val previous = last
            if (previous != null) {
                val due = previous.plus(MetricsPacing.GAP)
                val now = clock.instant()
                if (now.isBefore(due)) pause(due.toEpochMilli() - now.toEpochMilli())
            }
            if (!mayRead(account)) return false
            last = clock.instant()
            count++
            return true
        }
    }

    private inner class AccountRun(val account: Long, val reader: ResultsReader, val pacer: Pacer) {
        var stopped = false

        suspend fun readMessages(batches: List<List<autopost.core.domain.SentMessage>>): Int {
            var updated = 0
            for (batch in batches) {
                if (!pacer.next(account)) return halt(updated)
                when (val read = reader.read(batch.first().chatId, batch.map { it.messageId })) {
                    is ChatRead.Read -> updated += save(batch, read)
                    is ChatRead.Wait -> {
                        stop(read.seconds)
                        return updated
                    }
                    ChatRead.Unavailable -> Unit
                }
            }
            return updated
        }

        private fun save(batch: List<autopost.core.domain.SentMessage>, read: ChatRead.Read): Int =
            batch.count { m -> read.messages[m.messageId]?.also { metrics.record(m, it) } != null }

        suspend fun readMembers() {
            val today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
            for (d in destinations.list(account).filter { it.isMember }) {
                if (metrics.members(d.id, 1).firstOrNull()?.first == today) continue
                if (!pacer.next(account)) {
                    stopped = true
                    return
                }
                when (val m = reader.members(d.chatId)) {
                    is MembersRead.Count -> metrics.saveMembers(d.id, m.members)
                    is MembersRead.Wait -> {
                        stop(m.seconds)
                        return
                    }
                    MembersRead.Unavailable -> Unit
                }
            }
        }

        /** Another part of the app made the account wait or paused it during the read: stop at once. */
        private fun halt(updated: Int): Int {
            stopped = true
            return updated
        }

        private fun stop(seconds: Long) {
            posts.waitAccount(account, clock.instant().plusSeconds(seconds.coerceAtLeast(1)), ACTOR)
            stopped = true
        }
    }

    private companion object {
        const val ACTOR = "results"
    }
}
