package autopost.desktop

import autopost.core.data.ContactView
import autopost.core.data.InquiryReply
import autopost.core.data.InquiryView
import autopost.core.data.NewInquiry
import autopost.core.domain.Action
import autopost.core.domain.ChatRead
import autopost.core.domain.InboxRules
import autopost.core.domain.InquiryOutcome
import autopost.core.domain.MetricsPacing
import autopost.core.domain.Person
import autopost.core.domain.Role
import autopost.core.domain.SendAction
import autopost.core.domain.SendErrors
import autopost.core.domain.TeamPermissions
import autopost.core.logging.LogChannel
import autopost.scheduler.MembersRead
import autopost.scheduler.ResultsChecker
import autopost.scheduler.ResultsReader
import autopost.scheduler.SchedulerPlaces
import autopost.telegram.IncomingMessage
import autopost.telegram.MembersAnswer
import autopost.telegram.PostingResult
import autopost.telegram.TelegramInbox
import autopost.telegram.TelegramResults
import autopost.telegram.TelegramSignIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Background work for results and the inbox (PLAN.md Sprint 13). Results are read again on start and every few hours,
 * paced (see [ResultsChecker]). Each signed-in account's inbox listens only to private chats and replies to our own posts;
 * Telegram's service account and bots are never kept (guardrail 10). It reads only: replies go out on a person's press.
 */
class ResultsRunner(private val services: AppServices, private val telegram: TelegramService) {
    private val log = services.logs.logger(LogChannel.APP, "results")

    /** One listener per account, tied to the session it listens to: a new sign-in gets a new listener. */
    private val listening = ConcurrentHashMap<Long, Pair<TelegramSignIn, Job>>()

    /** Our live messages (chat to message ids), kept in memory so the TDLib update thread never waits on the database. */
    @Volatile private var ours: Map<Long, Set<Long>> = emptyMap()
    private var jobs: List<Job> = emptyList()

    private val checker = ResultsChecker(
        services.metrics,
        services.posts,
        SchedulerPlaces(services.destinations, services.health),
        { account -> telegram.readySession(account)?.let { ReaderAdapter(TelegramResults(it)) } },
        services.clock,
        pause = { ms -> delay(ms) },
    )

    @Synchronized
    fun start() {
        if (jobs.isNotEmpty()) return
        jobs = listOf(
            // The inbox follows sign-ins at once, so no message is missed while results are read.
            services.scope.launch {
                while (isActive) {
                    runCatching { listenToInboxes() }.onFailure { log.warn("Inbox start failed: ${it::class.simpleName}") }
                    delay(INBOX_LOOP_MS)
                }
            },
            services.scope.launch {
                // The first read waits a little after start, so signing in and the scheduler go first.
                delay(START_DELAY_MS)
                while (isActive) {
                    runCatching { checker.recheck() }
                        .onSuccess { log.info("Results read: ${it.updated} posts in ${it.requests} requests") }
                        .onFailure { log.warn("Results read failed: ${it::class.simpleName}") }
                    delay(MetricsPacing.EVERY.toMillis())
                }
            },
        )
    }

    /** One inbox listener per signed-in account and session; listeners of gone accounts or old sessions are stopped. */
    private fun listenToInboxes() {
        ours = services.metrics.toRecheck().first.groupBy { it.chatId }.mapValues { (_, list) -> list.map { it.messageId }.toSet() }
        val accounts = telegram.cards.value.map { it.account.id }.toSet()
        (listening.keys - accounts).forEach { listening.remove(it)?.second?.cancel() }
        for (id in accounts) {
            val session = telegram.readySession(id)
            val current = listening[id]
            when {
                session == null -> listening.remove(id)?.second?.cancel()
                current == null || current.first !== session || !current.second.isActive -> {
                    current?.second?.cancel()
                    listening[id] = session to listen(id, TelegramInbox(session))
                }
            }
        }
    }

    private fun listen(id: Long, inbox: TelegramInbox): Job {
        inbox.want { chatId, messageId -> ours[chatId]?.contains(messageId) == true }
        return services.scope.launch {
            try {
                inbox.messages.collect { keep(id, it) }
            } finally {
                inbox.stop()
            }
        }
    }

    private fun keep(accountId: Long, m: IncomingMessage) {
        val ourPost = m.replyToMessageId?.let { services.metrics.isOurMessage(m.chatId, it) }
        val kind = InboxRules.kindOf(m.isPrivate, m.fromUserId, m.fromBot, ourPost != null, m.outgoing) ?: return
        if (m.text.isBlank()) return
        services.inbox.add(
            NewInquiry(
                accountId, m.chatId, m.messageId,
                checkNotNull(
                    m.fromUserId,
                ),
                m.fromName, m.fromUsername, kind, ourPost, m.text, m.date,
            ),
        )
    }

    private class ReaderAdapter(private val results: TelegramResults) : ResultsReader {
        override suspend fun read(chatId: Long, messageIds: List<Long>): ChatRead = results.read(chatId, messageIds)

        override suspend fun members(chatId: Long): MembersRead = when (val m = results.members(chatId)) {
            is MembersAnswer.Count -> MembersRead.Count(m.members)
            is MembersAnswer.Wait -> MembersRead.Wait(m.seconds)
            MembersAnswer.Unavailable -> MembersRead.Unavailable
        }
    }

    private companion object {
        const val INBOX_LOOP_MS = 5_000L
        const val START_DELAY_MS = 60_000L
    }
}

/** Why an inbox press did nothing. */
enum class InboxProblem { NOT_ALLOWED, NOT_FOUND, NOT_SIGNED_IN, ACCOUNT_PAUSED, WAITING, SEND_FAILED, EMPTY, DRY_RUN }

/**
 * The Inbox and Contacts pages (PLAN.md Sprint 13). The owner sees every inquiry and assigns them by hand; anyone else
 * with the inbox action sees only what was assigned to them. Replies are typed by a person and sent on one press. A
 * contact is deleted on request with everything they sent (guardrail 10).
 */
class InboxService(
    private val services: AppServices,
    private val telegram: TelegramService,
    private val person: () -> Person,
    /** Whether this build may send for real at all ([LiveGate], guardrail 12): only a release build. */
    private val buildMayGoLive: () -> Boolean = { false },
) {
    fun mayUse(): Boolean = TeamPermissions.allows(person(), Action.HANDLE_INBOX, services.team.overrides())

    fun isOwner(): Boolean = person().role == Role.OWNER

    fun list(): List<InquiryView> = when {
        !mayUse() -> emptyList()
        isOwner() -> services.inbox.list(null)
        else -> services.inbox.list(person().id)
    }

    fun replies(id: Long): List<InquiryReply> = if (visible(id) != null) services.inbox.replies(id) else emptyList()

    /** Owner only: who handles this inquiry. Only someone whose role has the inbox can be given one. */
    fun assign(id: Long, to: String?): Boolean {
        if (!isOwner() || services.inbox.byId(id) == null) return false
        if (to != null && !canHandle(to)) return false
        services.inbox.assign(id, to, person().id)
        return true
    }

    fun setOutcome(id: Long, outcome: InquiryOutcome?): Boolean {
        visible(id) ?: return false
        services.inbox.setOutcome(id, outcome, person().id)
        return true
    }

    /** Sends one reply a person typed, from the account that received the message, as a reply to it. */
    suspend fun reply(id: Long, text: String): InboxProblem? = withContext(services.io) {
        val q = visible(id) ?: return@withContext InboxProblem.NOT_FOUND
        val words = text.trim()
        val wait = services.posts.accountWaitUntil(q.accountId)?.takeIf { it.isAfter(services.clock.instant()) }
        val session = telegram.readySession(q.accountId)
        when {
            words.isEmpty() -> InboxProblem.EMPTY
            !buildMayGoLive() -> InboxProblem.DRY_RUN
            services.health.isPaused(q.accountId) -> InboxProblem.ACCOUNT_PAUSED
            wait != null -> InboxProblem.WAITING
            session == null -> InboxProblem.NOT_SIGNED_IN
            else -> when (val r = TelegramInbox(session).reply(q.chatId, q.messageId, words)) {
                is PostingResult.Failed -> InboxProblem.SEND_FAILED.also { obey(q, r) }
                // Sent, or perhaps sent: kept either way, so the person does not send it again by mistake.
                else -> null.also { services.inbox.addReply(id, words, person().id) }
            }
        }
    }

    /** Contacts are the owner's: names and notes of every buyer, so only the owner sees, edits and deletes them. */
    fun contacts(): List<ContactView> = if (isOwner()) services.inbox.contacts() else emptyList()

    fun saveContact(id: Long): ContactView? = visible(id)?.takeIf { isOwner() }?.let { services.inbox.saveContact(it, person().id) }

    fun setNotes(contactId: Long, notes: String): Boolean = isOwner().also {
        if (it) services.inbox.setNotes(contactId, notes, person().id)
    }

    /** Owner only: deletes a contact on request, with every message they sent us and every reply to them (guardrail 10). */
    fun deleteContact(contactId: Long): Boolean = isOwner().also { if (it) services.inbox.deleteContact(contactId, person().id) }

    /** Owner only: deletes everything one sender sent us, contact or not, on their request. */
    fun forgetSender(id: Long): Boolean {
        val q = visible(id)?.takeIf { isOwner() } ?: return false
        services.inbox.forgetUser(q.fromUserId, person().id)
        return true
    }

    private fun visible(id: Long): InquiryView? {
        if (!mayUse()) return null
        val q = services.inbox.byId(id) ?: return null
        return q.takeIf { isOwner() || it.assignedTo == person().id }
    }

    /** The people an inquiry can be given to: active members whose role has the inbox. */
    fun assignable(): List<autopost.core.data.TeamMember> = services.team.members().filter {
        it.active && TeamPermissions.allows(it.asPerson(), Action.HANDLE_INBOX, services.team.overrides())
    }

    private fun canHandle(personId: String): Boolean {
        val member = services.team.members().firstOrNull { Person.memberId(it.id) == personId && it.active } ?: return false
        return TeamPermissions.allows(member.asPerson(), Action.HANDLE_INBOX, services.team.overrides())
    }

    /** What Telegram's refusal means, as for any send (guardrail 3): the account or the group waits, or is paused. */
    internal fun obey(q: InquiryView, failed: PostingResult.Failed) {
        val now = services.clock.instant()
        val group = services.destinations.list(q.accountId).firstOrNull { it.chatId == q.chatId }
        when (val action = SendErrors.map(failed.code, failed.message)) {
            is SendAction.WaitAccount -> services.posts.waitAccount(q.accountId, now.plusSeconds(action.seconds), person().id)
            is SendAction.WaitPost -> group?.let { services.posts.waitDestination(it.id, now.plusSeconds(action.seconds), person().id) }
            SendAction.PauseAccount -> telegram.recordWarning(q.accountId, autopost.core.domain.HealthEventType.SPAM_LIMIT, failed.message)
            SendAction.PauseDestination -> group?.let { services.destinations.pause(it.id, person().id) }
            else -> Unit
        }
    }
}
