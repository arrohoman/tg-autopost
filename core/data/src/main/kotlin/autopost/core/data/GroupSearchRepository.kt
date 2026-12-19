package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.data.db.Found_group
import autopost.core.domain.AdminRequestGate
import autopost.core.domain.AdminRequestKind
import autopost.core.domain.AdminRequests
import autopost.core.domain.CommunityKind
import autopost.core.domain.CommunityStage
import autopost.core.domain.FoundGroup
import autopost.core.domain.FoundGroups
import autopost.core.domain.JoinGate
import autopost.core.domain.JoinLimits
import autopost.core.domain.JoinOutcome
import autopost.core.domain.SearchSource
import autopost.core.domain.StageMove
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** The last join try for a chat: who tried, how it ended and when. */
data class JoinTry(val accountId: Long, val outcome: JoinOutcome, val at: Instant)

/** A request sent to a group's admin, as it was sent. */
data class SentAdminRequest(val kind: AdminRequestKind, val adminUsername: String, val text: String, val sentAt: Instant)

data class AdminRequestDraft(val adminUsername: String, val text: String)

/** How one join try ended, as Telegram said. */
data class JoinAttempt(val outcome: JoinOutcome, val detail: String = "", val floodSeconds: Long? = null)

/** A request a person just sent. */
data class AdminRequestSent(val kind: AdminRequestKind, val adminUsername: String, val text: String)

/** What recording a sent request did. */
sealed interface AdminRequestRecord {
    /** [stageMoved] is false when the group's stage had changed meanwhile and could not move to Permission asked. */
    data class Recorded(val kind: AdminRequestKind, val stageMoved: Boolean = true) : AdminRequestRecord

    data class Refused(val gate: AdminRequestGate) : AdminRequestRecord

    data object NotFound : AdminRequestRecord
}

/**
 * Found groups (kept 7 days), join tries and their limits, and admin requests (PLAN.md Sprint 12, CLAUDE.md guardrail 5).
 * Join tries and sent requests are append-only; every try counts toward the day's limit, whatever it ended in.
 */
class GroupSearchRepository(
    private val db: AutopostDatabase,
    private val clock: Clock,
    private val audit: AuditLog,
    private val destinations: DestinationRepository,
) {
    private val q get() = db.groupSearchQueries

    /** Keeps what Telegram said about each group, adding the sources that found it before, and drops stale ones. */
    fun keep(groups: List<FoundGroup>): List<FoundGroup> = DbLock.run {
        db.transactionWithResult {
            q.dropFoundBefore(clock.instant().minus(FoundGroups.KEEP).toEpochMilli())
            groups.map { fresh ->
                val merged = FoundGroups.merge(q.foundByChat(fresh.chatId).executeAsOneOrNull()?.toFound(), fresh)
                q.keepFound(
                    merged.chatId, merged.title, merged.username, merged.kind.name, merged.members?.toLong(), merged.description,
                    if (merged.joinByRequest) 1 else 0, merged.sources.joinToString(",") { it.name }, merged.lookedUpAt.toEpochMilli(),
                )
                merged
            }
        }
    }

    /** A kept group looked up within 7 days, by @username; null means it must be looked up again through Telegram. */
    fun freshByUsername(username: String): FoundGroup? = DbLock.run {
        q.foundByUsername(username).executeAsOneOrNull()?.toFound()?.takeIf { FoundGroups.isFresh(it, clock.instant()) }
    }

    fun found(chatId: Long): FoundGroup? = DbLock.run { q.foundByChat(chatId).executeAsOneOrNull()?.toFound() }

    /** Every group found in the last 7 days, newest first. */
    fun recent(): List<FoundGroup> = DbLock.run {
        q.foundSince(clock.instant().minus(FoundGroups.KEEP).toEpochMilli()).executeAsList().map { it.toFound() }
    }

    /** Whether [accountId] may try one more join now (guardrail 5). A paused account never joins. */
    fun joinGate(accountId: Long, perDay: Int): JoinGate = DbLock.run {
        val now = clock.instant()
        val tries = q.joinTriesSince(accountId, now.minus(Duration.ofDays(2)).toEpochMilli()).executeAsList().map(Instant::ofEpochMilli)
        val stop = q.joinStopFor(accountId).executeAsOneOrNull()?.let(Instant::ofEpochMilli)
        JoinLimits.check(tries, stop, perDay, now)
    }

    /**
     * Records one join try. A flood wait stops joining for the wait plus a day. A joined group becomes this account's
     * destination at the Joined stage, paused until a permission record is on file (guardrails 1 and 4).
     */
    fun recordJoin(accountId: Long, group: FoundGroup, attempt: JoinAttempt, actor: String, newDestination: NewDestinationDefaults): Unit =
        DbLock.run {
            db.transaction {
                val (outcome, detail, floodSeconds) = attempt
                val now = clock.instant()
                q.addJoinTry(accountId, group.chatId, outcome.name, detail.take(DETAIL_MAX), actor, now.toEpochMilli())
                if (outcome == JoinOutcome.FLOOD_WAIT) {
                    q.setJoinStop(accountId, JoinLimits.stopAfterFlood(floodSeconds ?: DEFAULT_FLOOD_SECONDS, now).toEpochMilli())
                }
                audit.append(actor, "group.join", "chat:${group.chatId}", "account:$accountId ${outcome.name} $detail".trim())
                if (outcome == JoinOutcome.JOINED) destinations.addJoined(accountId, group.asJoinedChat(), newDestination, actor)
            }
        }

    fun lastJoinTry(chatId: Long): JoinTry? = DbLock.run {
        q.lastJoinTryForChat(chatId).executeAsOneOrNull()?.let {
            JoinTry(it.account_id, JoinOutcome.valueOf(it.outcome), Instant.ofEpochMilli(it.at_ms))
        }
    }

    fun adminRequests(communityId: Long): List<SentAdminRequest> = DbLock.run {
        q.adminRequestsFor(communityId).executeAsList().map {
            SentAdminRequest(AdminRequestKind.valueOf(it.kind), it.admin_username, it.text, Instant.ofEpochMilli(it.sent_at_ms))
        }
    }

    /** Whether a request may go to this group's admin now, from the account that owns the group. */
    fun adminRequestGate(communityId: Long, accountPaused: Boolean): AdminRequestGate? = DbLock.run {
        val group = destinations.byId(communityId) ?: return@run null
        gateFor(communityId, group.accountId, group.stage, accountPaused)
    }

    /**
     * Records a request a person just sent, once Telegram took it (or may have taken it). It is always recorded, so it
     * counts toward the day and the group and is never sent again; a request of that kind already on file is the only
     * refusal. The group moves to Permission asked when its stage allows it.
     */
    fun recordAdminRequest(communityId: Long, sent: AdminRequestSent, actor: String): AdminRequestRecord = DbLock.run {
        val (kind, adminUsername, text) = sent
        val group = destinations.byId(communityId) ?: return@run AdminRequestRecord.NotFound
        if (q.adminRequestsFor(communityId).executeAsList().any { it.kind == kind.name }) {
            return@run AdminRequestRecord.Refused(AdminRequestGate.AlreadyAsked)
        }
        db.transactionWithResult {
            q.addAdminRequest(communityId, group.accountId, kind.name, adminUsername, text, actor, clock.instant().toEpochMilli())
            q.dropDraft(communityId)
            audit.append(actor, "admin_request.sent", "community:$communityId", "${kind.name} to @$adminUsername")
            val moved = AdminRequests.stageAfterSend(group.stage)?.let { to ->
                destinations.setStage(communityId, to, actor) ==
                    StageMove.Allowed
            }
            AdminRequestRecord.Recorded(kind, stageMoved = moved ?: true)
        }
    }

    fun draft(communityId: Long): AdminRequestDraft? = DbLock.run {
        q.draftFor(communityId).executeAsOneOrNull()?.let { AdminRequestDraft(it.admin_username, it.text) }
    }

    fun saveDraft(communityId: Long, draft: AdminRequestDraft): Unit = DbLock.run {
        q.saveDraft(communityId, draft.adminUsername.trim().removePrefix("@"), draft.text, clock.instant().toEpochMilli())
    }

    private fun gateFor(communityId: Long, accountId: Long, stage: CommunityStage, accountPaused: Boolean): AdminRequestGate {
        val now = clock.instant()
        val sent = q.adminRequestsFor(communityId).executeAsList()
            .associate { AdminRequestKind.valueOf(it.kind) to Instant.ofEpochMilli(it.sent_at_ms) }
        val byAccount = q.adminRequestsByAccountSince(accountId, now.minus(Duration.ofDays(2)).toEpochMilli()).executeAsList()
            .map(Instant::ofEpochMilli)
        return AdminRequests.check(stage, sent, byAccount, accountPaused, now)
    }

    private fun Found_group.toFound(): FoundGroup = FoundGroup(
        chatId = chat_id,
        title = title,
        username = username,
        kind = CommunityKind.valueOf(kind),
        members = members?.toInt(),
        description = description,
        joinByRequest = join_by_request == 1L,
        sources = sources.split(',').mapNotNull { s -> SearchSource.entries.firstOrNull { it.name == s } }.toSet(),
        lookedUpAt = Instant.ofEpochMilli(looked_up_at_ms),
    )

    private fun FoundGroup.asJoinedChat() = autopost.core.domain.JoinedChat(chatId, title, username, kind)

    private companion object {
        const val DETAIL_MAX = 300
        const val DEFAULT_FLOOD_SECONDS = 60L
    }
}
