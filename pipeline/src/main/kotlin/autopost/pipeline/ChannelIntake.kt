package autopost.pipeline

import autopost.core.data.CatalogSource
import autopost.core.data.ChannelPosts
import autopost.core.data.IngestResult
import autopost.core.data.ProductRepository
import autopost.core.data.ProductSources
import autopost.core.data.TrackedMessage
import autopost.core.domain.ChannelMessage
import autopost.core.domain.ChannelReadError
import autopost.core.domain.ChannelReader
import autopost.core.domain.Outcome
import autopost.core.domain.SourceKind
import java.security.MessageDigest
import java.time.Clock

/**
 * Brings products in from the owner's channel. A new post becomes a product; an edited post is a check with the new
 * words (price and stock changes become history, a content change is noticed); a deleted post archives its product;
 * a post that repeats a live product is skipped. Posts that are not in the agreed format are left alone.
 */
class ChannelIntake(
    private val repo: ProductRepository,
    private val sources: ProductSources,
    private val posts: ChannelPosts,
    private val reader: ChannelReader,
    private val clock: Clock,
) : SourceCheck {
    override suspend fun check(source: CatalogSource): CheckReport {
        require(source.kind == SourceKind.CHANNEL) { "not a channel source" }
        val chatId = source.location.toLongOrNull()
        val refusal = if (chatId == null) "the channel id is not a number" else waitingFor(source)
        return if (chatId == null || refusal != null) CheckReport(failed = refusal) else read(source, chatId)
    }

    /** Telegram's wait is obeyed in full, for the whole account (guardrail 3): nothing is asked before it is over. */
    private fun waitingFor(source: CatalogSource): String? {
        val until = source.accountId?.let(sources::accountWaitUntil) ?: return null
        return if (until.isAfter(clock.instant())) "Telegram asked this account to wait until $until" else null
    }

    private suspend fun read(source: CatalogSource, chatId: Long): CheckReport {
        val live = posts.live(source.id)
        val known = when (val answer = lookUp(chatId, live)) {
            is Outcome.Err -> return failed(source, answer.error, CheckReport())
            is Outcome.Ok -> answer.value
        }
        // Edits first: a post that is still there is a check with its current words.
        var report = live.fold(CheckReport()) { so, tracked -> known[tracked.messageId]?.let { take(source, it, so) } ?: so }
        val fresh = when (val answer = reader.newerThan(chatId, posts.lastMessageId(source.id), PAGE)) {
            is Outcome.Err -> return failed(source, answer.error, report)
            is Outcome.Ok -> answer.value
        }
        report = fresh.fold(report) { so, message -> take(source, message, so) }
        report =
            applyDeletions(
                source,
                live.filter { known[it.messageId] == null },
                everyPostGone =
                live.isNotEmpty() && known.values.all { it == null },
                freshPosts = fresh.size,
                report,
            )
        if (report.failed == null) sources.touchSourceRun(source.id)
        return report
    }

    private suspend fun lookUp(chatId: Long, live: List<TrackedMessage>): Outcome<Map<Long, ChannelMessage?>, ChannelReadError> {
        val found = mutableMapOf<Long, ChannelMessage?>()
        for (chunk in live.chunked(LOOKUP_CHUNK)) {
            when (val answer = reader.lookup(chatId, chunk.map { it.messageId })) {
                is Outcome.Err -> return answer
                is Outcome.Ok -> found += answer.value
            }
        }
        return Outcome.Ok(found)
    }

    /**
     * Archives the products of deleted posts. When every known post seems gone at once, access to the channel may have
     * been lost instead: then the deletions are applied only if new posts can be read (access proven), or after
     * [VANISH_CONFIRMATIONS] checks in a row show the same thing. New posts are read either way, so nothing gets stuck.
     */
    private fun applyDeletions(
        source: CatalogSource,
        vanished: List<TrackedMessage>,
        everyPostGone: Boolean,
        freshPosts: Int,
        report: CheckReport,
    ): CheckReport {
        if (vanished.isEmpty()) {
            sources.clearSuspicion(source.id)
            return report
        }
        if (everyPostGone && freshPosts == 0) {
            val count = sources.suspect(source.id, ProductChecker.signature(vanished.map { it.messageId.toString() }))
            if (count < VANISH_CONFIRMATIONS) {
                return report.copy(
                    failed = "every known post vanished at once (check $count of $VANISH_CONFIRMATIONS); nothing archived yet",
                )
            }
        }
        vanished.forEach { posts.deleted(source.id, it.messageId) }
        sources.clearSuspicion(source.id)
        return report.copy(notFound = report.notFound + vanished.size)
    }

    private fun take(source: CatalogSource, message: ChannelMessage, report: CheckReport): CheckReport {
        val hash = sha256(message.text.trim())
        val tracked = posts.tracked(source.id, message.id)
        if (tracked != null && (tracked.deleted || tracked.textHash == hash)) return report
        return when (val parsed = ChannelPostParser.parse(message.id, message.text)) {
            ChannelPostParser.Parsed.NotAProductPost, is ChannelPostParser.Parsed.Invalid -> {
                // Remembered, so the same words are not read again. An edit that breaks a product post keeps its product as it was.
                posts.remember(source.id, message.id, tracked?.productId, hash)
                report
            }
            is ChannelPostParser.Parsed.Product -> ingest(source, message.id, parsed, hash, report)
        }
    }

    private fun ingest(
        source: CatalogSource,
        messageId: Long,
        parsed: ChannelPostParser.Parsed.Product,
        hash: String,
        report: CheckReport,
    ): CheckReport = when (val result = repo.ingest(source.id, parsed.listing, parsed.productType)) {
        is IngestResult.Created -> {
            posts.remember(source.id, messageId, result.productId, hash)
            report.copy(created = report.created + 1)
        }
        is IngestResult.Updated -> {
            posts.remember(source.id, messageId, result.productId, hash)
            report.copy(updated = report.updated + 1)
        }
        is IngestResult.Duplicate -> {
            posts.remember(source.id, messageId, null, hash)
            report.copy(duplicates = report.duplicates + 1)
        }
    }

    private fun failed(source: CatalogSource, error: ChannelReadError, report: CheckReport): CheckReport {
        val accountId = source.accountId
        if (error is ChannelReadError.FloodWait && accountId != null) {
            sources.blockAccountReads(accountId, clock.instant().plusSeconds(error.seconds))
        }
        return report.copy(failed = describe(error))
    }

    private fun describe(error: ChannelReadError): String = when (error) {
        is ChannelReadError.FloodWait -> "Telegram asked to wait ${error.seconds} seconds"
        is ChannelReadError.Failed -> error.reason
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private companion object {
        const val LOOKUP_CHUNK = 100
        const val PAGE = 200
        const val VANISH_CONFIRMATIONS = 3
    }
}
