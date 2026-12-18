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
        val chatId = source.location.toLongOrNull() ?: return CheckReport(failed = "the channel id is not a number")
        // Telegram's wait is obeyed in full, for the whole account (guardrail 3): nothing is asked before it is over.
        val blockedUntil = sources.sourceById(source.id)?.blockedUntil
        if (blockedUntil != null && blockedUntil.isAfter(clock.instant())) {
            return CheckReport(failed = "Telegram asked this account to wait until $blockedUntil")
        }
        val rechecked = recheckKnown(source, chatId)
        if (rechecked.failed != null) return rechecked
        val report = readNew(source, chatId, rechecked)
        if (report.failed == null) sources.touchSourceRun(source.id)
        return report
    }

    /** Posts we already know: an edit is a check with the new words, a missing one was deleted. */
    private suspend fun recheckKnown(source: CatalogSource, chatId: Long): CheckReport {
        var report = CheckReport()
        for (chunk in posts.live(source.id).chunked(LOOKUP_CHUNK)) {
            val found = when (val answer = reader.lookup(chatId, chunk.map { it.messageId })) {
                is Outcome.Err -> return failed(source, answer.error, report)
                is Outcome.Ok -> answer.value
            }
            // If every known post seems to be gone at once, access to the channel was probably lost: archive nothing.
            if (chunk.size > 1 && chunk.all { found[it.messageId] == null }) {
                return report.copy(failed = "every known post vanished at once; nothing was archived")
            }
            report = chunk.fold(report) { so, tracked -> applyKnown(source, tracked, found[tracked.messageId], so) }
        }
        return report
    }

    private fun applyKnown(source: CatalogSource, tracked: TrackedMessage, message: ChannelMessage?, report: CheckReport): CheckReport {
        if (message != null) return take(source, message, report)
        posts.deleted(source.id, tracked.messageId)
        return report.copy(notFound = report.notFound + 1)
    }

    private suspend fun readNew(source: CatalogSource, chatId: Long, so: CheckReport): CheckReport =
        when (val fresh = reader.newerThan(chatId, posts.lastMessageId(source.id), PAGE)) {
            is Outcome.Err -> failed(source, fresh.error, so)
            is Outcome.Ok -> fresh.value.fold(so) { report, message -> take(source, message, report) }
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
    }
}
