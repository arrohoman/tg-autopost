package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import autopost.core.domain.ApprovalMode
import autopost.core.domain.DailyHours
import autopost.core.domain.EffectiveRules
import autopost.core.domain.Outcome
import autopost.core.domain.PostType
import autopost.core.domain.PostingMode
import autopost.core.domain.ProductType
import autopost.core.domain.RuleCodec
import autopost.core.domain.RuleField
import autopost.core.domain.RuleSet
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.DateTimeParseException
import java.time.format.TextStyle
import java.util.Locale

/** The Rules tab's values while they are being edited. Starts from what the destination has now. */
class RulesForm private constructor(e: EffectiveRules) {
    var perDay by mutableStateOf(e.maxPostsPerDay.toString())
    var perWeek by mutableStateOf(e.maxPostsPerWeek.toString())
    var gapHours by mutableStateOf(e.minGapHours.toString())
    var postTypes by mutableStateOf(e.postTypes)
    var hours by mutableStateOf(RuleCodec.encode(RuleSet(hours = e.hours)).values.single())
    var days by mutableStateOf(e.days)
    var languages by mutableStateOf(e.languages?.sorted()?.joinToString(", ").orEmpty())
    var productTypes by mutableStateOf(e.productTypes)
    var links by mutableStateOf(e.linksAllowed)
    var approval by mutableStateOf(e.approvalMode)
    var posting by mutableStateOf(e.postingMode)
    var typing by mutableStateOf(e.typingStatus)

    /** The values as a rule set, or a plain message saying which one is wrong. Empty languages mean any language. */
    fun toRuleSet(): Outcome<RuleSet, String> {
        val day = count(perDay) ?: return bad(RuleField.MAX_POSTS_PER_DAY)
        val week = count(perWeek) ?: return bad(RuleField.MAX_POSTS_PER_WEEK)
        val gap = count(gapHours) ?: return bad(RuleField.MIN_GAP_HOURS)
        val window = parseHours(hours) ?: return bad(RuleField.HOURS)
        val langs = languages.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val langSet = if (langs.isEmpty()) {
            null
        } else {
            (RuleCodec.decode(mapOf(RuleField.LANGUAGES.key to langs.joinToString(","))) as? Outcome.Ok)?.value?.languages
                ?: return bad(RuleField.LANGUAGES)
        }
        return Outcome.Ok(RuleSet(day, week, gap, postTypes, window, days, langSet, productTypes, links, approval, posting, typing))
    }

    private fun bad(field: RuleField): Outcome<RuleSet, String> = Outcome.Err(Strings.format("rules.bad", Strings["rule.${field.key}"]))

    private fun count(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it >= 0 }

    companion object {
        fun from(effective: EffectiveRules): RulesForm = RulesForm(effective)

        /** "10:00-21:00", several joined by commas; a span may run past midnight ("22:00-02:00"), and 24:00 ends the day. */
        fun parseHours(text: String): DailyHours? {
            if (text.isBlank()) return DailyHours.NEVER
            val parts = text.split(",").map { span ->
                val (start, end) = span.trim().split("-").takeIf { it.size == 2 } ?: return null
                val s = time(start) ?: return null
                val e = time(end) ?: return null
                DailyHours.between(s, e)
            }
            return DailyHours.unionOf(parts)
        }

        private fun time(text: String): LocalTime? = try {
            if (text.trim() == "24:00") LocalTime.MIDNIGHT else LocalTime.parse(text.trim())
        } catch (_: DateTimeParseException) {
            null
        }
    }
}

/** The Rules tab's fields. A field the admin's word decides is shown but cannot be changed. */
@Composable
fun RulesFields(form: RulesForm, locked: Set<RuleField>) {
    fun label(field: RuleField) = Strings["rule.${field.key}"] + if (field in locked) Strings["rules.lockedSuffix"] else ""
    fun open(field: RuleField) = field !in locked

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Field(label(RuleField.MAX_POSTS_PER_DAY), form.perDay, open(RuleField.MAX_POSTS_PER_DAY)) { form.perDay = it.filter(Char::isDigit) }
        Field(label(RuleField.MAX_POSTS_PER_WEEK), form.perWeek, open(RuleField.MAX_POSTS_PER_WEEK)) {
            form.perWeek =
                it.filter(Char::isDigit)
        }
        Field(label(RuleField.MIN_GAP_HOURS), form.gapHours, open(RuleField.MIN_GAP_HOURS)) { form.gapHours = it.filter(Char::isDigit) }
        Field(label(RuleField.HOURS), form.hours, open(RuleField.HOURS)) { form.hours = it }
        Text(label(RuleField.DAYS), style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            DayOfWeek.entries.forEach { day ->
                Tick(day.getDisplayName(TextStyle.SHORT, Locale.ENGLISH), day in form.days, open(RuleField.DAYS)) {
                    form.days = if (it) form.days + day else form.days - day
                }
            }
        }
        Text(label(RuleField.POST_TYPES), style = MaterialTheme.typography.bodySmall)
        Row {
            PostType.entries.forEach { t ->
                Tick(Strings["postType.${t.name}"], t in form.postTypes, open(RuleField.POST_TYPES)) {
                    form.postTypes = if (it) form.postTypes + t else form.postTypes - t
                }
            }
        }
        Text(label(RuleField.PRODUCT_TYPES), style = MaterialTheme.typography.bodySmall)
        Row {
            ProductType.entries.forEach { t ->
                Tick(Strings["productType.${t.name}"], t in form.productTypes, open(RuleField.PRODUCT_TYPES)) {
                    form.productTypes = if (it) form.productTypes + t else form.productTypes - t
                }
            }
        }
        Field(label(RuleField.LANGUAGES), form.languages, open(RuleField.LANGUAGES)) { form.languages = it }
        Tick(label(RuleField.LINKS_ALLOWED), form.links, open(RuleField.LINKS_ALLOWED)) { form.links = it }
        Tick(label(RuleField.TYPING_STATUS), form.typing, open(RuleField.TYPING_STATUS)) { form.typing = it }
        Text(label(RuleField.APPROVAL_MODE), style = MaterialTheme.typography.bodySmall)
        ApprovalMode.entries.forEach { m ->
            Choice(Strings["approval.${m.name}"], form.approval == m, open(RuleField.APPROVAL_MODE)) {
                form.approval =
                    m
            }
        }
        Text(label(RuleField.POSTING_MODE), style = MaterialTheme.typography.bodySmall)
        PostingMode.entries.forEach { m ->
            Choice(Strings["posting.${m.name}"], form.posting == m, open(RuleField.POSTING_MODE)) {
                form.posting =
                    m
            }
        }
    }
}
