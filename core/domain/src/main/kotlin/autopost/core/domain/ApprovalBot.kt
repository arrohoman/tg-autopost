package autopost.core.domain

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Random

/**
 * Pairing codes for the approval bot (PLAN.md Sprint 9). The owner makes a 6-digit code for one person in Settings; that
 * person sends it to the bot from their own Telegram within 10 minutes, and the bot links their Telegram user to them.
 * Codes live only in memory and work once. Wrong tries are counted per Telegram user: after [MAX_WRONG_PER_USER] that
 * user's tries are ignored, so one stranger cannot end anyone's code; after [MAX_WRONG_TOTAL] wrong tries from everyone
 * together, every open code ends, so guessing stays hopeless.
 */
class PairingCodes(private val random: Random = SecureRandom()) {
    private class Open(val personId: String, val code: String, val expires: Instant)

    private val open = mutableListOf<Open>()
    private val wrongByUser = mutableMapOf<Long, Int>()
    private var wrongTotal = 0

    /** A new code for [personId]; an older open code for the same person stops working. */
    @Synchronized
    fun issue(personId: String, now: Instant): String {
        tidy(now)
        open.removeAll { it.personId == personId }
        var code: String
        do {
            code = (0 until DIGITS).map { random.nextInt(BASE) }.joinToString("")
        } while (open.any { it.code == code })
        open += Open(personId, code, now.plus(LIFETIME))
        return code
    }

    /** The person a code was made for, or null. A wrong or late code is counted and never says which part was wrong. */
    @Synchronized
    fun redeem(text: String, fromUser: Long, now: Instant): String? {
        tidy(now)
        if (open.isEmpty() || (wrongByUser[fromUser] ?: 0) >= MAX_WRONG_PER_USER) return null
        val typed = text.trim()
        val match = open.firstOrNull { sameCode(it.code, typed) }
        if (match == null) {
            wrongByUser[fromUser] = (wrongByUser[fromUser] ?: 0) + 1
            wrongTotal++
            if (wrongTotal >= MAX_WRONG_TOTAL) open.clear()
            return null
        }
        open.remove(match)
        return match.personId
    }

    @Synchronized
    fun hasOpenCode(personId: String, now: Instant): Boolean = open.any { it.personId == personId && it.expires > now }

    /** Old codes go; once none is open, the wrong-try counts start again. */
    private fun tidy(now: Instant) {
        open.removeAll { it.expires <= now }
        if (open.isEmpty()) {
            wrongByUser.clear()
            wrongTotal = 0
        }
    }

    private fun sameCode(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    companion object {
        const val DIGITS: Int = 6
        const val MAX_WRONG_PER_USER: Int = 5
        const val MAX_WRONG_TOTAL: Int = 20
        val LIFETIME: Duration = Duration.ofMinutes(10)
        private const val BASE = 10
    }
}

/**
 * What a bot button carries (at most 64 bytes, Telegram's limit). Post buttons carry the start of the post's content
 * hash, so a button on an old message can never decide a post whose words, template or product changed since.
 */
sealed interface BotButton {
    data class Approve(val postId: Long, val hash: String) : BotButton

    data class Reject(val postId: Long, val hash: String) : BotButton

    data class RejectBecause(val postId: Long, val hash: String, val reason: RejectReason) : BotButton

    data class Edit(val postId: Long, val hash: String) : BotButton

    /** Product buttons carry the day the alert went out (days since 1970, UTC), so an old alert stops working. */
    data class KeepPosting(val productId: Long, val day: Long) : BotButton

    data class PauseProduct(val productId: Long, val day: Long) : BotButton

    data class ArchiveProduct(val productId: Long, val day: Long) : BotButton

    companion object {
        const val HASH_CHARS: Int = 16
        const val MAX_BYTES: Int = 64
        private val HEX = Regex("[0-9a-f]{$HASH_CHARS}")

        fun hashOf(contentHash: String): String = contentHash.take(HASH_CHARS)

        fun encode(button: BotButton): String = when (button) {
            is Approve -> "a:${button.postId}:${button.hash}"
            is Reject -> "r:${button.postId}:${button.hash}"
            is RejectBecause -> "rr:${button.postId}:${button.hash}:${button.reason.ordinal}"
            is Edit -> "e:${button.postId}:${button.hash}"
            is KeepPosting -> "k:${button.productId}:${button.day}"
            is PauseProduct -> "p:${button.productId}:${button.day}"
            is ArchiveProduct -> "x:${button.productId}:${button.day}"
        }.also { require(it.toByteArray().size <= MAX_BYTES) { "button data too long" } }

        /** Reads button data strictly; anything else is null and does nothing. */
        fun parse(data: String): BotButton? {
            if (data.toByteArray().size > MAX_BYTES) return null
            val parts = data.split(":")
            val id = parts.getOrNull(1)?.takeIf { it.length <= MAX_ID_DIGITS }?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            val hash = parts.getOrNull(2)?.takeIf { HEX.matches(it) }
            val day = parts.getOrNull(2)?.takeIf { DAY.matches(it) }?.toLong()
            return when {
                parts.size == POST_PARTS && parts[0] in PRODUCT_KINDS && day != null -> productButton(parts[0], id, day)
                parts.size == POST_PARTS && hash != null -> postButton(parts[0], id, hash)
                parts.size == REASON_PARTS && parts[0] == "rr" && hash != null ->
                    parts[REASON_PARTS - 1].toIntOrNull()?.let { RejectReason.entries.getOrNull(it) }?.let { RejectBecause(id, hash, it) }
                else -> null
            }
        }

        private fun productButton(kind: String, id: Long, day: Long): BotButton? = when (kind) {
            "k" -> KeepPosting(id, day)
            "p" -> PauseProduct(id, day)
            "x" -> ArchiveProduct(id, day)
            else -> null
        }

        /** How many days a product alert's buttons keep working. */
        const val PRODUCT_BUTTON_DAYS: Long = 2

        private fun postButton(kind: String, id: Long, hash: String): BotButton? = when (kind) {
            "a" -> Approve(id, hash)
            "r" -> Reject(id, hash)
            "e" -> Edit(id, hash)
            else -> null
        }

        private const val MAX_ID_DIGITS = 19
        private val DAY = Regex("[0-9]{1,7}")
        private val PRODUCT_KINDS = setOf("k", "p", "x")
        private const val POST_PARTS = 3
        private const val REASON_PARTS = 4
    }
}

/** What a paired person can type to the bot. Unpaired people can only send a pairing code. */
sealed interface BotCommand {
    /** "/pair 123456", "/start 123456" or the six digits alone. */
    data class Pair(val code: String) : BotCommand

    data object Queue : BotCommand

    data object PauseAll : BotCommand

    data object Summary : BotCommand

    data object Unpair : BotCommand

    data object Help : BotCommand

    data object Cancel : BotCommand

    /** Not a command: words, for example the new words of an edit. */
    data class Words(val text: String) : BotCommand

    companion object {
        private val CODE = Regex("[0-9]{${PairingCodes.DIGITS}}")

        fun parse(text: String): BotCommand {
            val t = text.trim()
            if (CODE.matches(t)) return Pair(t)
            val word = t.substringBefore(' ').substringBefore('@').lowercase()
            val rest = t.substringAfter(' ', "").trim()
            return when (word) {
                "/pair", "/start" -> if (CODE.matches(rest)) Pair(rest) else Help
                "/queue" -> Queue
                "/pauseall" -> PauseAll
                "/summary" -> Summary
                "/unpair" -> Unpair
                "/help" -> Help
                "/cancel" -> Cancel
                else -> Words(text)
            }
        }
    }
}

/** When the owner's daily summary goes out: once a day, at [SUMMARY_TIME] in the owner's time zone or the first chance after. */
object DailySummaryRule {
    val SUMMARY_TIME: LocalTime = LocalTime.of(9, 0)

    fun isDue(lastSent: LocalDate?, now: Instant, zone: ZoneId, at: LocalTime = SUMMARY_TIME): Boolean {
        val local = now.atZone(zone)
        return local.toLocalTime() >= at && (lastSent == null || lastSent < local.toLocalDate())
    }
}
