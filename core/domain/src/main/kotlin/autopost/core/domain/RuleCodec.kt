package autopost.core.domain

import java.time.DayOfWeek

/** A stored rule value that could not be read. */
data class RuleCodecError(val key: String, val value: String)

/** How rule values are stored: one text value per field, the same for presets, destinations and the admin's word. */
object RuleCodec {
    private val LANGUAGE = Regex("[a-z]{2,3}(-[A-Za-z0-9]{2,8})?")
    private val SPAN = Regex("(\\d{2}):(\\d{2})-(\\d{2}):(\\d{2})")
    private const val MINUTES_PER_HOUR = 60

    fun encode(rules: RuleSet): Map<String, String> = buildMap {
        rules.maxPostsPerDay?.let { put(RuleField.MAX_POSTS_PER_DAY.key, it.toString()) }
        rules.maxPostsPerWeek?.let { put(RuleField.MAX_POSTS_PER_WEEK.key, it.toString()) }
        rules.minGapHours?.let { put(RuleField.MIN_GAP_HOURS.key, it.toString()) }
        rules.postTypes?.let { put(RuleField.POST_TYPES.key, names(it)) }
        rules.hours?.let {
            put(RuleField.HOURS.key, it.spans().joinToString(",") { (s, e) -> "${DailyHours.clock(s)}-${DailyHours.clock(e)}" })
        }
        rules.days?.let { put(RuleField.DAYS.key, names(it)) }
        rules.languages?.let { put(RuleField.LANGUAGES.key, it.sorted().joinToString(",")) }
        rules.productTypes?.let { put(RuleField.PRODUCT_TYPES.key, names(it)) }
        rules.linksAllowed?.let { put(RuleField.LINKS_ALLOWED.key, it.toString()) }
        rules.approvalMode?.let { put(RuleField.APPROVAL_MODE.key, it.name) }
        rules.postingMode?.let { put(RuleField.POSTING_MODE.key, it.name) }
        rules.typingStatus?.let { put(RuleField.TYPING_STATUS.key, it.toString()) }
    }

    /** Unknown keys are skipped, so an older build can read rules a newer one wrote. A bad value is an error. */
    fun decode(stored: Map<String, String>): Outcome<RuleSet, RuleCodecError> {
        var rules = RuleSet()
        for ((key, value) in stored) {
            val field = RuleField.byKey(key) ?: continue
            val one = decodeField(field, value) ?: return Outcome.Err(RuleCodecError(key, value))
            rules = rules.overlay(one)
        }
        return Outcome.Ok(rules)
    }

    @Suppress("CyclomaticComplexMethod") // One branch per field.
    private fun decodeField(field: RuleField, value: String): RuleSet? = when (field) {
        RuleField.MAX_POSTS_PER_DAY -> count(value)?.let { RuleSet(maxPostsPerDay = it) }
        RuleField.MAX_POSTS_PER_WEEK -> count(value)?.let { RuleSet(maxPostsPerWeek = it) }
        RuleField.MIN_GAP_HOURS -> count(value)?.let { RuleSet(minGapHours = it) }
        RuleField.POST_TYPES -> enums<PostType>(value)?.let { RuleSet(postTypes = it) }
        RuleField.HOURS -> hours(value)?.let { RuleSet(hours = it) }
        RuleField.DAYS -> enums<DayOfWeek>(value)?.let { RuleSet(days = it) }
        RuleField.LANGUAGES -> languages(value)?.let { RuleSet(languages = it) }
        RuleField.PRODUCT_TYPES -> enums<ProductType>(value)?.let { RuleSet(productTypes = it) }
        RuleField.LINKS_ALLOWED -> value.toBooleanStrictOrNull()?.let { RuleSet(linksAllowed = it) }
        RuleField.APPROVAL_MODE -> ApprovalMode.entries.firstOrNull { it.name == value }?.let { RuleSet(approvalMode = it) }
        RuleField.POSTING_MODE -> PostingMode.entries.firstOrNull { it.name == value }?.let { RuleSet(postingMode = it) }
        RuleField.TYPING_STATUS -> value.toBooleanStrictOrNull()?.let { RuleSet(typingStatus = it) }
    }

    private fun count(value: String): Int? = value.toIntOrNull()?.takeIf { it >= 0 }

    private fun <E : Enum<E>> names(set: Set<E>): String = set.map { it.name }.sorted().joinToString(",")

    private inline fun <reified E : Enum<E>> enums(value: String): Set<E>? {
        if (value.isEmpty()) return emptySet()
        val parsed = value.split(",").map { name -> enumValues<E>().firstOrNull { it.name == name } }
        return if (parsed.any { it == null }) null else parsed.filterNotNull().toSet()
    }

    private fun languages(value: String): Set<String>? {
        if (value.isEmpty()) return emptySet()
        val codes = value.split(",")
        return if (codes.all { LANGUAGE.matches(it) }) codes.toSet() else null
    }

    private fun hours(value: String): DailyHours? {
        if (value.isEmpty()) return DailyHours.NEVER
        val spans = value.split(",").map { span ->
            val parts = SPAN.matchEntire(span)?.groupValues?.drop(1)?.map { it.toInt() } ?: return null
            val (startHour, startMinute, endHour) = parts
            spanOf(startHour, startMinute, endHour, parts.last()) ?: return null
        }
        return DailyHours.unionOf(spans)
    }

    /** [startHour]:[startMinute] up to [endHour]:[endMinute], in order and within the day (24:00 at most). */
    private fun spanOf(startHour: Int, startMinute: Int, endHour: Int, endMinute: Int): DailyHours? {
        val minutesOk = startMinute < MINUTES_PER_HOUR && endMinute < MINUTES_PER_HOUR
        val start = startHour * MINUTES_PER_HOUR + startMinute
        val end = endHour * MINUTES_PER_HOUR + endMinute
        return if (minutesOk && end > start && end <= DailyHours.MINUTES_PER_DAY) DailyHours.fromMinutes(start, end) else null
    }
}
