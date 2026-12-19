package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import java.time.Clock
import java.time.Instant
import autopost.core.data.db.Bot_pairing as PairingRow
import autopost.core.data.db.Bot_preview as PreviewRow

/** A person linked to their own Telegram user. The bot answers only these users, and only in a private chat. */
data class BotPairing(val personId: String, val telegramUserId: Long, val chatId: Long, val alerts: Boolean, val pairedAt: Instant)

/** A preview the bot sent: kept so its buttons can be taken away once the post is decided. */
data class BotPreview(val readyPostId: Long, val telegramUserId: Long, val chatId: Long, val messageId: Long)

/**
 * Approval bot pairings and previews (PLAN.md Sprint 9). Pairings are kept by Telegram user, apart from the bot token,
 * so a new token keeps them. A person has one pairing, and a Telegram user belongs to one person.
 */
class BotRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    private val q get() = db.botQueries

    fun pair(personId: String, telegramUserId: Long, chatId: Long, actor: String): BotPairing = DbLock.run {
        db.transactionWithResult {
            q.unpairPerson(personId)
            q.unpairUser(telegramUserId)
            q.pair(personId, telegramUserId, chatId, clock.millis())
            // The Telegram user ID is not written to the log: the person is enough.
            audit.append(actor, "bot.paired", personId)
            pairing(q.byPerson(personId).executeAsOne())
        }
    }

    fun unpair(personId: String, actor: String): Boolean = DbLock.run {
        db.transactionWithResult {
            if (q.byPerson(personId).executeAsOneOrNull() == null) return@transactionWithResult false
            q.unpairPerson(personId)
            audit.append(actor, "bot.unpaired", personId)
            true
        }
    }

    fun byUser(telegramUserId: Long): BotPairing? = DbLock.run { q.byUser(telegramUserId).executeAsOneOrNull()?.let(::pairing) }

    fun byPerson(personId: String): BotPairing? = DbLock.run { q.byPerson(personId).executeAsOneOrNull()?.let(::pairing) }

    fun pairings(): List<BotPairing> = DbLock.run { q.allPairings().executeAsList().map(::pairing) }

    fun setAlerts(personId: String, on: Boolean, actor: String): Unit = DbLock.run {
        db.transaction {
            q.setAlerts(if (on) 1 else 0, personId)
            audit.append(actor, if (on) "bot.alerts_on" else "bot.alerts_off", personId)
        }
    }

    fun addPreview(p: BotPreview): Unit = DbLock.run {
        q.addPreview(p.readyPostId, p.telegramUserId, p.chatId, p.messageId, clock.millis())
    }

    fun preview(readyPostId: Long, telegramUserId: Long): BotPreview? = DbLock.run {
        q.previewFor(readyPostId, telegramUserId).executeAsOneOrNull()?.let(::preview)
    }

    fun previews(): List<BotPreview> = DbLock.run { q.allPreviews().executeAsList().map(::preview) }

    fun removePreview(readyPostId: Long, telegramUserId: Long): Unit = DbLock.run { q.removePreview(readyPostId, telegramUserId) }

    private fun pairing(r: PairingRow) =
        BotPairing(r.person_id, r.telegram_user_id, r.chat_id, r.alerts == 1L, Instant.ofEpochMilli(r.paired_at_ms))

    private fun preview(r: PreviewRow) = BotPreview(r.ready_post_id, r.telegram_user_id, r.chat_id, r.message_id)
}
