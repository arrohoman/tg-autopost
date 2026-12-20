package autopost.core.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.IsoFields

/** Why a backup was made (PLAN.md Sprint 14). */
enum class BackupKind { DAILY, PRE_UPDATE, MANUAL }

/** A backup file in the backup folder. */
data class BackupFile(val name: String, val kind: BackupKind, val at: Instant)

/**
 * Which backups are kept (PLAN.md Sprint 14): the newest of each of the last [DAILY] days that have one, the newest of
 * each of the last [WEEKLY] ISO weeks that have one, and the [PRE_UPDATE] newest made before an update. Days and weeks
 * are UTC. Everything else may be deleted. A daily backup is due a day after the last one; a test restore a month after
 * the last.
 */
object BackupRotation {
    const val DAILY: Int = 7
    const val WEEKLY: Int = 4
    const val PRE_UPDATE: Int = 3
    val DAILY_EVERY: Duration = Duration.ofDays(1)
    val TEST_RESTORE_EVERY: Duration = Duration.ofDays(30)

    fun keep(all: List<BackupFile>): Set<String> {
        val regular = all.filter { it.kind != BackupKind.PRE_UPDATE }.sortedByDescending { it.at }
        val days = regular.groupBy { it.at.utcDay() }.entries.sortedByDescending { it.key }.take(DAILY).map { it.value.first().name }
        val weeks = regular.groupBy { it.at.isoWeek() }.entries.sortedByDescending { it.key }.take(WEEKLY).map { it.value.first().name }
        val updates = all.filter { it.kind == BackupKind.PRE_UPDATE }.sortedByDescending { it.at }.take(PRE_UPDATE).map { it.name }
        return (days + weeks + updates).toSet()
    }

    fun dailyDue(lastRegular: Instant?, now: Instant): Boolean = lastRegular == null || !now.isBefore(lastRegular.plus(DAILY_EVERY))

    fun testRestoreDue(lastTest: Instant?, now: Instant): Boolean = lastTest == null || !now.isBefore(lastTest.plus(TEST_RESTORE_EVERY))

    /** A backup file's name: when it was made (UTC) and why. Sorting by name sorts by time. */
    fun fileName(at: Instant, kind: BackupKind): String =
        "autopost-" + NAME_TIME.format(at.atOffset(ZoneOffset.UTC)) + "-" + kind.name.lowercase().replace('_', '-') + EXTENSION

    fun parse(name: String): BackupFile? {
        val m = NAME.matchEntire(name) ?: return null
        val at =
            runCatching { java.time.LocalDateTime.parse(m.groupValues[1], NAME_TIME).toInstant(ZoneOffset.UTC) }.getOrNull() ?: return null
        val kind = BackupKind.entries.firstOrNull { it.name.lowercase().replace('_', '-') == m.groupValues[2] } ?: return null
        return BackupFile(name, kind, at)
    }

    const val EXTENSION: String = ".apbk"
    private val NAME_TIME = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val NAME = Regex("""autopost-(\d{8}-\d{6})-([a-z-]+)\.apbk""")

    private fun Instant.utcDay(): LocalDate = atZone(ZoneOffset.UTC).toLocalDate()

    private fun Instant.isoWeek(): Int {
        val d = utcDay()
        return d.get(IsoFields.WEEK_BASED_YEAR) * WEEK_FACTOR + d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
    }

    private const val WEEK_FACTOR = 100
}

/** The rules a backup password must meet: long, since it protects every secret in the backup (guardrail 11). */
object BackupPasswords {
    const val MIN_LENGTH: Int = 12

    fun isStrongEnough(password: CharArray): Boolean =
        password.size >= MIN_LENGTH && password.any { it.isLetter() } && password.any { !it.isLetter() }
}

/** One item of the first-run checklist (PLAN.md Sprint 14). */
enum class ChecklistItem {
    API_KEYS,
    ACCOUNT_SIGNED_IN,
    WRITER,
    FONTS,
    HELPER,
    BOT_PAIRED,
    SEARCH_BOTS_STARTED,
    BACKUPS,
    TERMS_ACCEPTED,
    MODEL_LICENSE,
}

/** What the checklist looks at. */
data class ChecklistFacts(
    val apiKeysSaved: Boolean,
    val accountSignedIn: Boolean,
    /** An Ollama model is set, or a cloud AI key is saved. */
    val writerReady: Boolean,
    val fontsPresent: Boolean,
    val helperPresent: Boolean,
    val ownerBotPaired: Boolean,
    /** Every search bot that is switched on was started once by every signed-in account (true when none is on). */
    val searchBotsStarted: Boolean,
    /** A backup password and folder are set, and a backup was made. */
    val backupsReady: Boolean,
    /** The owner read and accepted the EULA and the privacy notice. */
    val termsAccepted: Boolean,
    /** No Ollama model is used, or the owner confirmed its license allows this use. */
    val modelLicenseChecked: Boolean,
)

/**
 * The first-run checklist (PLAN.md Sprint 14). Posting for real stays off until every item passes, on top of every other
 * rule: everything still starts in dry run and only the owner switches a destination live (guardrail 12).
 */
object FirstRunChecklist {
    fun status(f: ChecklistFacts): Map<ChecklistItem, Boolean> = mapOf(
        ChecklistItem.API_KEYS to f.apiKeysSaved,
        ChecklistItem.ACCOUNT_SIGNED_IN to f.accountSignedIn,
        ChecklistItem.WRITER to f.writerReady,
        ChecklistItem.FONTS to f.fontsPresent,
        ChecklistItem.HELPER to f.helperPresent,
        ChecklistItem.BOT_PAIRED to f.ownerBotPaired,
        ChecklistItem.SEARCH_BOTS_STARTED to f.searchBotsStarted,
        ChecklistItem.BACKUPS to f.backupsReady,
        ChecklistItem.TERMS_ACCEPTED to f.termsAccepted,
        ChecklistItem.MODEL_LICENSE to f.modelLicenseChecked,
    )

    fun complete(f: ChecklistFacts): Boolean = status(f).values.all { it }
}
