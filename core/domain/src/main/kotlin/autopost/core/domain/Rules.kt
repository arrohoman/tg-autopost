package autopost.core.domain

import autopost.core.domain.kit.Ceiling
import autopost.core.domain.kit.Strictness
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.BitSet

/** What a post looks like: a photo with a caption, or text only. */
enum class PostType { PHOTO, TEXT }

/** What is being sold (CLAUDE.md: game coins, gift cards, subscriptions). */
enum class ProductType { GAME_COINS, GIFT_CARDS, SUBSCRIPTIONS }

/** Every post waits for a person, or posts from an approved template may go without one (owner only, Sprint 8). */
enum class ApprovalMode { EVERY_POST, AUTO_FROM_TEMPLATES }

/** The app sends (TDLib), or the app prepares and a person sends. */
enum class PostingMode { AUTOMATIC, ASSISTED }

/**
 * The minutes of a day when posting is allowed, in the destination's own time zone. Any set of minutes can be
 * expressed, so the strictest of two rules is simply the minutes both allow.
 */
class DailyHours private constructor(private val minutes: BitSet) {
    fun contains(minuteOfDay: Int): Boolean = minutes[minuteOfDay]

    fun contains(time: LocalTime): Boolean = contains(time.hour * MINUTES_PER_HOUR + time.minute)

    fun isEmpty(): Boolean = minutes.isEmpty

    fun isSubsetOf(other: DailyHours): Boolean = (minutes.clone() as BitSet).apply { andNot(other.minutes) }.isEmpty

    fun intersect(other: DailyHours): DailyHours = DailyHours((minutes.clone() as BitSet).apply { and(other.minutes) })

    /** The allowed spans as [start, end) minute pairs, ends up to 1440 (midnight at the end of the day). */
    fun spans(): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        var start = minutes.nextSetBit(0)
        while (start in 0 until MINUTES_PER_DAY) {
            val end = minutes.nextClearBit(start).coerceAtMost(MINUTES_PER_DAY)
            out += start to end
            start = minutes.nextSetBit(end)
        }
        return out
    }

    override fun equals(other: Any?): Boolean = other is DailyHours && other.minutes == minutes

    override fun hashCode(): Int = minutes.hashCode()

    override fun toString(): String = "DailyHours(${spans().joinToString { (s, e) -> "${clock(s)}-${clock(e)}" }})"

    companion object {
        const val MINUTES_PER_DAY: Int = 1440
        private const val MINUTES_PER_HOUR = 60

        val ALL_DAY: DailyHours = fromMinutes(0, MINUTES_PER_DAY)
        val NEVER: DailyHours = DailyHours(BitSet(MINUTES_PER_DAY))

        /** [startMinute, endMinute) with 0 <= start <= end <= 1440. */
        fun fromMinutes(startMinute: Int, endMinute: Int): DailyHours {
            require(startMinute in 0..MINUTES_PER_DAY && endMinute in startMinute..MINUTES_PER_DAY) { "Bad span $startMinute-$endMinute" }
            return DailyHours(BitSet(MINUTES_PER_DAY).apply { set(startMinute, endMinute) })
        }

        /**
         * From [start] up to (not including) [end]. An end at or before the start wraps past midnight, so 22:00 to 02:00
         * is two spans, and a start equal to the end means the whole day.
         */
        fun between(start: LocalTime, end: LocalTime): DailyHours {
            val s = start.hour * MINUTES_PER_HOUR + start.minute
            val e = end.hour * MINUTES_PER_HOUR + end.minute
            return if (e > s) fromMinutes(s, e) else union(fromMinutes(s, MINUTES_PER_DAY), fromMinutes(0, e))
        }

        fun union(vararg parts: DailyHours): DailyHours = unionOf(parts.asList())

        fun unionOf(parts: Iterable<DailyHours>): DailyHours = DailyHours(
            BitSet(MINUTES_PER_DAY).apply {
                parts.forEach { or(it.minutes) }
            },
        )

        fun clock(minute: Int): String = "%02d:%02d".format(minute / MINUTES_PER_HOUR, minute % MINUTES_PER_HOUR)
    }
}

/** The fields of the Rules tab. The key is how a field is stored. */
enum class RuleField(val key: String) {
    MAX_POSTS_PER_DAY("max_posts_per_day"),
    MAX_POSTS_PER_WEEK("max_posts_per_week"),
    MIN_GAP_HOURS("min_gap_hours"),
    POST_TYPES("post_types"),
    HOURS("hours"),
    DAYS("days"),
    LANGUAGES("languages"),
    PRODUCT_TYPES("product_types"),
    LINKS_ALLOWED("links_allowed"),
    APPROVAL_MODE("approval_mode"),
    POSTING_MODE("posting_mode"),
    TYPING_STATUS("typing_status"),
    ;

    companion object {
        fun byKey(key: String): RuleField? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Some or all of a destination's rules. A null field says nothing. Used for defaults, presets, a destination's own
 * values, the admin's word in a permission record, and the ceilings. [languages] holds language codes; null means any.
 */
data class RuleSet(
    val maxPostsPerDay: Int? = null,
    val maxPostsPerWeek: Int? = null,
    val minGapHours: Int? = null,
    val postTypes: Set<PostType>? = null,
    val hours: DailyHours? = null,
    val days: Set<DayOfWeek>? = null,
    val languages: Set<String>? = null,
    val productTypes: Set<ProductType>? = null,
    val linksAllowed: Boolean? = null,
    val approvalMode: ApprovalMode? = null,
    val postingMode: PostingMode? = null,
    val typingStatus: Boolean? = null,
) {
    init {
        listOfNotNull(maxPostsPerDay, maxPostsPerWeek, minGapHours).forEach { require(it >= 0) { "Rule numbers cannot be negative" } }
    }

    /** The fields this set says something about. */
    val fields: Set<RuleField>
        get() = buildSet {
            if (maxPostsPerDay != null) add(RuleField.MAX_POSTS_PER_DAY)
            if (maxPostsPerWeek != null) add(RuleField.MAX_POSTS_PER_WEEK)
            if (minGapHours != null) add(RuleField.MIN_GAP_HOURS)
            if (postTypes != null) add(RuleField.POST_TYPES)
            if (hours != null) add(RuleField.HOURS)
            if (days != null) add(RuleField.DAYS)
            if (languages != null) add(RuleField.LANGUAGES)
            if (productTypes != null) add(RuleField.PRODUCT_TYPES)
            if (linksAllowed != null) add(RuleField.LINKS_ALLOWED)
            if (approvalMode != null) add(RuleField.APPROVAL_MODE)
            if (postingMode != null) add(RuleField.POSTING_MODE)
            if (typingStatus != null) add(RuleField.TYPING_STATUS)
        }

    /** [other]'s fields replace these where it says something (a preset, then a destination's own values). */
    fun overlay(other: RuleSet): RuleSet = RuleSet(
        maxPostsPerDay = other.maxPostsPerDay ?: maxPostsPerDay,
        maxPostsPerWeek = other.maxPostsPerWeek ?: maxPostsPerWeek,
        minGapHours = other.minGapHours ?: minGapHours,
        postTypes = other.postTypes ?: postTypes,
        hours = other.hours ?: hours,
        days = other.days ?: days,
        languages = other.languages ?: languages,
        productTypes = other.productTypes ?: productTypes,
        linksAllowed = other.linksAllowed ?: linksAllowed,
        approvalMode = other.approvalMode ?: approvalMode,
        postingMode = other.postingMode ?: postingMode,
        typingStatus = other.typingStatus ?: typingStatus,
    )

    /** Only the given fields. */
    fun only(keep: Set<RuleField>): RuleSet = RuleSet(
        maxPostsPerDay = maxPostsPerDay.takeIf { RuleField.MAX_POSTS_PER_DAY in keep },
        maxPostsPerWeek = maxPostsPerWeek.takeIf { RuleField.MAX_POSTS_PER_WEEK in keep },
        minGapHours = minGapHours.takeIf { RuleField.MIN_GAP_HOURS in keep },
        postTypes = postTypes.takeIf { RuleField.POST_TYPES in keep },
        hours = hours.takeIf { RuleField.HOURS in keep },
        days = days.takeIf { RuleField.DAYS in keep },
        languages = languages.takeIf { RuleField.LANGUAGES in keep },
        productTypes = productTypes.takeIf { RuleField.PRODUCT_TYPES in keep },
        linksAllowed = linksAllowed.takeIf { RuleField.LINKS_ALLOWED in keep },
        approvalMode = approvalMode.takeIf { RuleField.APPROVAL_MODE in keep },
        postingMode = postingMode.takeIf { RuleField.POSTING_MODE in keep },
        typingStatus = typingStatus.takeIf { RuleField.TYPING_STATUS in keep },
    )

    fun without(drop: Set<RuleField>): RuleSet = only(RuleField.entries.toSet() - drop)
}

/** A destination's rules with every field decided. [languages] null means any language. */
data class EffectiveRules(
    val maxPostsPerDay: Int,
    val maxPostsPerWeek: Int,
    val minGapHours: Int,
    val postTypes: Set<PostType>,
    val hours: DailyHours,
    val days: Set<DayOfWeek>,
    val languages: Set<String>?,
    val productTypes: Set<ProductType>,
    val linksAllowed: Boolean,
    val approvalMode: ApprovalMode,
    val postingMode: PostingMode,
    val typingStatus: Boolean,
) {
    fun asRuleSet(): RuleSet = RuleSet(
        maxPostsPerDay, maxPostsPerWeek, minGapHours, postTypes, hours, days, languages, productTypes, linksAllowed,
        approvalMode, postingMode, typingStatus,
    )

    /** True when nothing could ever be posted under these rules. */
    fun allowsNothing(): Boolean = maxPostsPerDay == 0 ||
        maxPostsPerWeek == 0 ||
        postTypes.isEmpty() ||
        hours.isEmpty() ||
        days.isEmpty() ||
        productTypes.isEmpty() ||
        languages?.isEmpty() == true

    /** May a post go out at [instant]? Judged in the destination's own [zone], never the PC's. */
    fun allowsAt(instant: Instant, zone: ZoneId): Boolean {
        val local = instant.atZone(zone)
        return local.dayOfWeek in days && hours.contains(local.toLocalTime())
    }

    /**
     * The first moment at or after [after] when the rules allow a post, or null if they never do. Daylight-saving gaps
     * move a start that does not exist forward; in an overlap the first of the two times is used.
     */
    fun nextAllowedAt(after: Instant, zone: ZoneId): Instant? {
        if (allowsAt(after, zone)) return after
        if (hours.isEmpty() || days.isEmpty()) return null
        val firstDay = after.atZone(zone).toLocalDate()
        for (offset in 0L..DAYS_TO_SEARCH) {
            val day: LocalDate = firstDay.plusDays(offset)
            if (day.dayOfWeek !in days) continue
            val start = hours.spans().map { (s, _) -> ZonedDateTime.of(day, LocalTime.of(s / MIN_PER_H, s % MIN_PER_H), zone).toInstant() }
                .filter { !it.isBefore(after) && allowsAt(it, zone) }
                .minOrNull()
            if (start != null) return start
        }
        return null
    }

    private companion object {
        const val DAYS_TO_SEARCH = 8L
        const val MIN_PER_H = 60
    }
}

/** Limits no rule may pass (CLAUDE.md guardrail 2). Rules can only make posting stricter. */
object Ceilings {
    /** At most one post a day per group, unless the admin allowed more. */
    const val POSTS_PER_GROUP_PER_DAY: Int = 1

    /** A random gap of 3 to 10 minutes between an account's posts (used by the planner, Sprint 10). */
    const val ACCOUNT_GAP_MIN_MINUTES: Int = 3
    const val ACCOUNT_GAP_MAX_MINUTES: Int = 10

    /** At most 20 groups per account per day (planner, Sprint 10). */
    const val GROUPS_PER_ACCOUNT_PER_DAY: Int = 20

    /** Warn when the same text goes to more than 5 groups (planner, Sprint 10). */
    const val SAME_TEXT_WARNING_GROUPS: Int = 5

    /** The ceilings for one destination, given what its admin agreed to. */
    fun forDestination(adminTerms: RuleSet?): RuleSet = RuleSet(maxPostsPerDay = adminTerms?.maxPostsPerDay ?: POSTS_PER_GROUP_PER_DAY)
}

/** Why a value was not saved as typed. */
enum class SaveChange {
    /** Above a ceiling: saved as the ceiling. */
    CLAMPED_TO_CEILING,

    /** The admin's word decides this field; it cannot be set here. */
    LOCKED_BY_ADMIN,
}

data class RulesToSave(val rules: RuleSet, val changes: Map<RuleField, SaveChange>)

/**
 * The rules engine.
 * - The chosen values are the defaults, then a preset, then the destination's own values, each replacing the one before
 *   where it says something.
 * - The admin's word decides the fields it covers (they are locked): there the admin's value replaces the chosen one,
 *   so an admin who allowed two posts a day really gets two, not the default one.
 * - Strictest wins against the ceilings: the result is never looser than a ceiling, the admin's word, or the chosen
 *   values of the fields the admin's word does not cover.
 */
object RulesEngine {
    fun chosen(fallback: RuleSet, preset: RuleSet?, own: RuleSet): RuleSet = fallback.overlay(preset ?: RuleSet()).overlay(own)

    fun resolve(chosen: RuleSet, adminTerms: RuleSet?, fallback: RuleSet = Defaults.NEW_DESTINATION_RULES): EffectiveRules {
        val full = fallback.overlay(chosen).overlay(adminTerms ?: RuleSet())
        val strict = strictest(full, Ceilings.forDestination(adminTerms))
        return EffectiveRules(
            maxPostsPerDay = checkNotNull(strict.maxPostsPerDay),
            maxPostsPerWeek = checkNotNull(strict.maxPostsPerWeek),
            minGapHours = checkNotNull(strict.minGapHours),
            postTypes = checkNotNull(strict.postTypes),
            hours = checkNotNull(strict.hours),
            days = checkNotNull(strict.days),
            languages = strict.languages,
            productTypes = checkNotNull(strict.productTypes),
            linksAllowed = checkNotNull(strict.linksAllowed),
            approvalMode = checkNotNull(strict.approvalMode),
            postingMode = checkNotNull(strict.postingMode),
            typingStatus = checkNotNull(strict.typingStatus),
        )
    }

    /** The fields the admin's word decides. The Rules tab shows them and does not let anyone change them. */
    fun lockedFields(adminTerms: RuleSet?): Set<RuleField> = Ceiling.locked(adminTerms?.fields.orEmpty(), RuleField.entries.toSet())

    /**
     * What a destination's own values are saved as: a value above a ceiling is saved as the ceiling, and a field the
     * admin's word decides is not saved at all.
     */
    fun toSave(own: RuleSet, adminTerms: RuleSet?): RulesToSave {
        val locked = Ceiling.locked(lockedFields(adminTerms), own.fields)
        val free = own.without(locked)
        val clamped = strictest(free, Ceilings.forDestination(adminTerms)).only(free.fields)
        val changes = locked.associateWith { SaveChange.LOCKED_BY_ADMIN } +
            free.fields.filter { valueOf(free, it) != valueOf(clamped, it) }.associateWith { SaveChange.CLAMPED_TO_CEILING }
        return RulesToSave(clamped, changes)
    }

    /** Field by field, the stricter of the two. A field only one of them sets is taken from that one. */
    fun strictest(a: RuleSet, b: RuleSet): RuleSet = RuleSet(
        maxPostsPerDay = Ceiling.merge(a.maxPostsPerDay, b.maxPostsPerDay, Strictness.atMost),
        maxPostsPerWeek = Ceiling.merge(a.maxPostsPerWeek, b.maxPostsPerWeek, Strictness.atMost),
        minGapHours = Ceiling.merge(a.minGapHours, b.minGapHours, Strictness.atLeast),
        postTypes = Ceiling.merge(a.postTypes, b.postTypes, Strictness.allowedByBoth()),
        hours = Ceiling.merge(a.hours, b.hours) { x, y -> x.intersect(y) },
        days = Ceiling.merge(a.days, b.days, Strictness.allowedByBoth()),
        languages = Ceiling.merge(a.languages, b.languages, Strictness.allowedByBoth()),
        productTypes = Ceiling.merge(a.productTypes, b.productTypes, Strictness.allowedByBoth()),
        linksAllowed = Ceiling.merge(a.linksAllowed, b.linksAllowed, Strictness.onlyIfBoth),
        approvalMode = Ceiling.merge(a.approvalMode, b.approvalMode, APPROVAL_STRICTEST_FIRST),
        postingMode = Ceiling.merge(a.postingMode, b.postingMode, POSTING_STRICTEST_FIRST),
        typingStatus = Ceiling.merge(a.typingStatus, b.typingStatus, Strictness.onlyIfBoth),
    )

    private val APPROVAL_STRICTEST_FIRST =
        Strictness.rankedAll(ApprovalMode.entries, listOf(setOf(ApprovalMode.EVERY_POST), setOf(ApprovalMode.AUTO_FROM_TEMPLATES)))
    private val POSTING_STRICTEST_FIRST =
        Strictness.rankedAll(PostingMode.entries, listOf(setOf(PostingMode.ASSISTED), setOf(PostingMode.AUTOMATIC)))

    /** Is [rules] at least as strict as [other] in every field [other] says something about? */
    @Suppress("CyclomaticComplexMethod") // One check per field.
    fun isAtLeastAsStrict(rules: EffectiveRules, other: RuleSet): Boolean {
        val r = rules
        return (other.maxPostsPerDay == null || r.maxPostsPerDay <= other.maxPostsPerDay) &&
            (other.maxPostsPerWeek == null || r.maxPostsPerWeek <= other.maxPostsPerWeek) &&
            (other.minGapHours == null || r.minGapHours >= other.minGapHours) &&
            (other.postTypes == null || other.postTypes.containsAll(r.postTypes)) &&
            (other.hours == null || r.hours.isSubsetOf(other.hours)) &&
            (other.days == null || other.days.containsAll(r.days)) &&
            (other.languages == null || (r.languages != null && other.languages.containsAll(r.languages))) &&
            (other.productTypes == null || other.productTypes.containsAll(r.productTypes)) &&
            (other.linksAllowed == null || other.linksAllowed || !r.linksAllowed) &&
            (
                other.approvalMode == null ||
                    other.approvalMode == ApprovalMode.AUTO_FROM_TEMPLATES ||
                    r.approvalMode == ApprovalMode.EVERY_POST
                ) &&
            (other.postingMode == null || other.postingMode == PostingMode.AUTOMATIC || r.postingMode == PostingMode.ASSISTED) &&
            (other.typingStatus == null || other.typingStatus || !r.typingStatus)
    }

    @Suppress("CyclomaticComplexMethod") // One branch per field.
    private fun valueOf(rules: RuleSet, field: RuleField): Any? = when (field) {
        RuleField.MAX_POSTS_PER_DAY -> rules.maxPostsPerDay
        RuleField.MAX_POSTS_PER_WEEK -> rules.maxPostsPerWeek
        RuleField.MIN_GAP_HOURS -> rules.minGapHours
        RuleField.POST_TYPES -> rules.postTypes
        RuleField.HOURS -> rules.hours
        RuleField.DAYS -> rules.days
        RuleField.LANGUAGES -> rules.languages
        RuleField.PRODUCT_TYPES -> rules.productTypes
        RuleField.LINKS_ALLOWED -> rules.linksAllowed
        RuleField.APPROVAL_MODE -> rules.approvalMode
        RuleField.POSTING_MODE -> rules.postingMode
        RuleField.TYPING_STATUS -> rules.typingStatus
    }
}
