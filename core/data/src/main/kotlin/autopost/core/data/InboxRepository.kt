package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.data.db.Inquiry
import autopost.core.domain.InquiryKind
import autopost.core.domain.InquiryOutcome
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/** An incoming message the inbox keeps. */
data class NewInquiry(
    val accountId: Long,
    val chatId: Long,
    val messageId: Long,
    val fromUserId: Long,
    val fromName: String,
    val fromUsername: String?,
    val kind: InquiryKind,
    val postId: Long?,
    val text: String,
    val receivedAt: Instant,
)

data class InquiryView(
    val id: Long,
    val accountId: Long,
    val chatId: Long,
    val messageId: Long,
    val fromUserId: Long,
    val fromName: String,
    val fromUsername: String?,
    val kind: InquiryKind,
    val postId: Long?,
    val text: String,
    val receivedAt: Instant,
    val assignedTo: String?,
    val outcome: InquiryOutcome?,
)

data class InquiryReply(val text: String, val actor: String, val sentAt: Instant)

data class ContactView(val id: Long, val name: String, val username: String?, val telegramUserId: Long?, val notes: String)

data class Campaign(val id: Long, val name: String, val startsOn: LocalDate, val endsOn: LocalDate, val productIds: Set<Long>)

data class InboxStats(val open: Int, val received: Int, val sold: Int)

/** How many inquiries a post brought, and how many ended in a sale. */
data class InquiryCount(val inquiries: Int, val sold: Int)

/**
 * The inbox, contacts and campaigns (PLAN.md Sprint 13). Buyer messages and contacts stay on this PC and are deleted on
 * request with everything they wrote (guardrail 10); the audit log keeps that a deletion happened, never what was said.
 */
class InboxRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    private val q get() = db.inboxQueries
    private val c get() = db.contactQueries

    /** Keeps an incoming message once. False if it was already kept. */
    fun add(n: NewInquiry): Boolean = DbLock.run {
        db.transactionWithResult {
            q.addInquiry(
                n.accountId, n.chatId, n.messageId, n.fromUserId, n.fromName.take(NAME_MAX), n.fromUsername, n.kind.name, n.postId,
                n.text.take(TEXT_MAX), n.receivedAt.toEpochMilli(),
            )
            changes() > 0
        }
    }

    /** Newest first. Only the owner sees all; anyone else sees what was assigned to them. */
    fun list(assignedTo: String?, limit: Long = LIST_MAX): List<InquiryView> = DbLock.run {
        (if (assignedTo == null) q.inquiries(limit) else q.inquiriesFor(assignedTo, limit)).executeAsList().map { it.view() }
    }

    fun byId(id: Long): InquiryView? = DbLock.run { q.inquiryById(id).executeAsOneOrNull()?.view() }

    fun assign(id: Long, to: String?, actor: String): Unit = DbLock.run {
        db.transaction {
            q.assign(to, id)
            audit.append(actor, "inquiry.assigned", "inquiry:$id", to ?: "(nobody)")
        }
    }

    fun setOutcome(id: Long, outcome: InquiryOutcome?, actor: String): Unit = DbLock.run {
        db.transaction {
            q.setOutcome(outcome?.name, id)
            audit.append(actor, "inquiry.outcome", "inquiry:$id", outcome?.name ?: "(open)")
        }
    }

    /** A reply a person typed and sent. Kept as it was sent. */
    fun addReply(id: Long, text: String, actor: String): Unit = DbLock.run {
        db.transaction {
            q.addReply(id, text, actor, clock.millis())
            audit.append(actor, "inquiry.replied", "inquiry:$id")
        }
    }

    fun replies(id: Long): List<InquiryReply> = DbLock.run {
        q.repliesFor(id).executeAsList().map { InquiryReply(it.text, it.actor, Instant.ofEpochMilli(it.sent_at_ms)) }
    }

    /** Inquiries and sales per post since [since]. */
    fun countsByPost(since: Instant): Map<Long, InquiryCount> = DbLock.run {
        q.inquiryCountsSince(since.toEpochMilli()).executeAsList().associate { r ->
            r.post_id to InquiryCount(r.n.toInt(), (r.sold as Number?)?.toInt() ?: 0)
        }
    }

    /** Open inquiries, and inquiries and sales since [since], counted in the database (no list limit). */
    fun stats(since: Instant): InboxStats = DbLock.run {
        val r = q.inquiryStats(since.toEpochMilli(), since.toEpochMilli()).executeAsOne()
        InboxStats((r.open_count as Number?)?.toInt() ?: 0, (r.received as Number?)?.toInt() ?: 0, (r.sold as Number?)?.toInt() ?: 0)
    }

    fun contacts(): List<ContactView> = DbLock.run { c.all().executeAsList().map { it.view() } }

    /** Saves the person behind an inquiry as a contact, once. */
    fun saveContact(inquiry: InquiryView, actor: String): ContactView = DbLock.run {
        c.byTelegramUser(inquiry.fromUserId).executeAsOneOrNull()?.view() ?: db.transactionWithResult {
            val now = clock.millis()
            c.insertFromTelegram(inquiry.fromName, inquiry.fromUsername, inquiry.fromUserId, "", now, now)
            val id = c.lastId().executeAsOne()
            audit.append(actor, "contact.added", "contact:$id")
            checkNotNull(c.byId(id).executeAsOneOrNull()).view()
        }
    }

    fun setNotes(id: Long, notes: String, actor: String): Unit = DbLock.run {
        db.transaction {
            c.setNotes(notes.take(NOTES_MAX), clock.millis(), id)
            audit.append(actor, "contact.notes", "contact:$id")
        }
    }

    /**
     * Deletes a contact on request, with every message they sent us and every reply to them (guardrail 10). The audit log
     * records only that it happened.
     */
    fun deleteContact(id: Long, actor: String): Unit = DbLock.run {
        db.transaction {
            val contact = c.byId(id).executeAsOneOrNull() ?: return@transaction
            contact.telegram_user_id?.let { user ->
                q.deleteRepliesFromUser(user)
                q.deleteInquiriesFromUser(user)
            }
            c.deleteById(id)
            audit.append(actor, "contact.deleted_on_request", "contact:$id")
        }
    }

    /** Deletes everything one Telegram user sent us, even with no contact saved (a request by someone not in Contacts). */
    fun forgetUser(telegramUserId: Long, actor: String): Unit = DbLock.run {
        db.transaction {
            c.byTelegramUser(telegramUserId).executeAsOneOrNull()?.let { c.deleteById(it.id) }
            q.deleteRepliesFromUser(telegramUserId)
            q.deleteInquiriesFromUser(telegramUserId)
            audit.append(actor, "inbox.user_forgotten", "telegram-user")
        }
    }

    fun addCampaign(name: String, startsOn: LocalDate, endsOn: LocalDate, productIds: Set<Long>, actor: String): Long = DbLock.run {
        db.transactionWithResult {
            q.addCampaign(name.trim(), startsOn.toString(), endsOn.toString(), clock.millis())
            val id = q.lastCampaignId().executeAsOne()
            productIds.forEach { q.addCampaignProduct(id, it) }
            audit.append(actor, "campaign.added", "campaign:$id", name.trim())
            id
        }
    }

    fun campaigns(): List<Campaign> = DbLock.run {
        q.campaigns().executeAsList().map {
            Campaign(
                it.id,
                it.name,
                LocalDate.parse(it.starts_on),
                LocalDate.parse(it.ends_on),
                q.campaignProducts(it.id).executeAsList().toSet(),
            )
        }
    }

    private fun changes(): Long = db.inboxQueries.changes().executeAsOne()

    private fun Inquiry.view() = InquiryView(
        id, account_id, chat_id, message_id, from_user_id, from_name, from_username, InquiryKind.valueOf(kind), post_id, text,
        Instant.ofEpochMilli(received_at_ms), assigned_to, outcome?.let(InquiryOutcome::valueOf),
    )

    private fun autopost.core.data.db.Contact.view() = ContactView(id, name, telegram_username, telegram_user_id, notes)

    private companion object {
        const val NAME_MAX = 200
        const val TEXT_MAX = 4_000
        const val NOTES_MAX = 4_000
        const val LIST_MAX = 500L
    }
}
