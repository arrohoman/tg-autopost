package autopost.core.domain

/**
 * The owner's settings (PLAN.md Sprint 8), typed. Each is stored as text under its own key, so every change is one
 * audit row. Values are checked on the way in: a number past its ceiling is saved as the ceiling (guardrail 2).
 */
data class AppSettings(
    /** Copied into each new destination when it is found; existing destinations keep what they have. */
    val newDestinationRules: RuleSet = Defaults.NEW_DESTINATION_RULES,
    val priceJumpPercent: Int = Defaults.PRICE_JUMP_PERCENT,
    val joinsPerDay: Int = Defaults.JOINS_PER_DAY,
    /** What {link} is filled with: the order links, one per line. Always shown as typed, in English. */
    val orderLinks: String = "",
    /** What {support} is filled with. */
    val supportLink: String = "",
    /** The owner's sample post, used for style only (Sprint 7). */
    val samplePost: String = "",
    /** The template new ready posts use, if any. */
    val defaultTemplateId: String = "",
    /** When on, nobody approves words they typed themselves. */
    val noSelfApproval: Boolean = false,
    /** The Ollama model on this PC that writes drafts first (for example qwen3:8b). Blank skips Ollama. */
    val ollamaModel: String = "",
)

/** Why a setting was not saved as typed. */
enum class SettingProblem {
    /** Saved as its ceiling or floor. */
    CLAMPED,

    /** Auto-approve is set per destination by the owner, never as a default for new ones. */
    AUTO_APPROVE_NOT_A_DEFAULT,

    /** A link that is not an https:// or t.me address. */
    NOT_A_LINK,

    /** Not a model name Ollama could have. */
    NOT_A_MODEL_NAME,
}

data class CheckedSettings(val settings: AppSettings, val problems: Map<String, SettingProblem>)

object AppSettingsRules {
    const val MIN_PRICE_JUMP_PERCENT: Int = 1
    const val MAX_PRICE_JUMP_PERCENT: Int = 50
    const val MAX_SAMPLE_POST: Int = 2_000
    const val MAX_LINKS_TEXT: Int = 500

    const val KEY_RULE_PREFIX: String = "defaults.rule."
    const val KEY_PRICE_JUMP: String = "price.jump_percent"
    const val KEY_JOINS: String = "joins.per_day"
    const val KEY_ORDER_LINKS: String = "links.order"
    const val KEY_SUPPORT_LINK: String = "links.support"
    const val KEY_SAMPLE_POST: String = "post.sample"
    const val KEY_TEMPLATE: String = "template.default"
    const val KEY_NO_SELF_APPROVAL: String = "approval.no_self"
    const val KEY_OLLAMA_MODEL: String = "ai.ollama_model"
    const val MAX_MODEL_NAME: Int = 100

    private val MODEL_NAME = Regex("[A-Za-z0-9._:/-]+")

    private val LINK = Regex("""(https://|t\.me/|@)[^\s<>"']+""")

    /** Checks and clamps everything the owner typed. Nothing past a ceiling is kept. */
    fun check(wanted: AppSettings): CheckedSettings {
        val problems = linkedMapOf<String, SettingProblem>()
        val resolved = RulesEngine.resolve(wanted.newDestinationRules, adminTerms = null).asRuleSet()
        val rules = if (resolved.approvalMode == ApprovalMode.EVERY_POST) {
            resolved
        } else {
            problems[KEY_RULE_PREFIX + RuleField.APPROVAL_MODE.key] = SettingProblem.AUTO_APPROVE_NOT_A_DEFAULT
            resolved.overlay(RuleSet(approvalMode = ApprovalMode.EVERY_POST))
        }
        RuleField.entries.filter { RuleCodec.encode(rules.only(setOf(it))) != RuleCodec.encode(wanted.newDestinationRules.only(setOf(it))) }
            .forEach { problems.putIfAbsent(KEY_RULE_PREFIX + it.key, SettingProblem.CLAMPED) }
        val jump = wanted.priceJumpPercent.coerceIn(MIN_PRICE_JUMP_PERCENT, MAX_PRICE_JUMP_PERCENT)
        if (jump != wanted.priceJumpPercent) problems[KEY_PRICE_JUMP] = SettingProblem.CLAMPED
        val joins = wanted.joinsPerDay.coerceIn(0, Defaults.JOINS_PER_DAY)
        if (joins != wanted.joinsPerDay) problems[KEY_JOINS] = SettingProblem.CLAMPED
        val order = links(wanted.orderLinks, KEY_ORDER_LINKS, problems)
        val support = links(wanted.supportLink, KEY_SUPPORT_LINK, problems)
        val model = wanted.ollamaModel.trim().takeIf { it.isEmpty() || (it.length <= MAX_MODEL_NAME && MODEL_NAME.matches(it)) }
        if (model == null) problems[KEY_OLLAMA_MODEL] = SettingProblem.NOT_A_MODEL_NAME
        val sample = wanted.samplePost.take(MAX_SAMPLE_POST)
        if (sample != wanted.samplePost) problems[KEY_SAMPLE_POST] = SettingProblem.CLAMPED
        return CheckedSettings(
            wanted.copy(
                newDestinationRules = rules,
                priceJumpPercent = jump,
                joinsPerDay = joins,
                orderLinks = order,
                supportLink = support,
                samplePost = sample,
                defaultTemplateId = wanted.defaultTemplateId.trim(),
                ollamaModel = model.orEmpty(),
            ),
            problems,
        )
    }

    /** Each line must be a link; a line that is not is dropped and reported. */
    private fun links(text: String, key: String, problems: MutableMap<String, SettingProblem>): String {
        val lines = text.take(MAX_LINKS_TEXT).lines().map { it.trim() }.filter { it.isNotEmpty() }
        val good = lines.filter { LINK.matches(it) }
        if (good.size != lines.size) problems[key] = SettingProblem.NOT_A_LINK
        return good.joinToString("\n")
    }

    /** The settings as stored text, one key each. */
    fun encode(settings: AppSettings): Map<String, String> = buildMap {
        RuleCodec.encode(settings.newDestinationRules).forEach { (k, v) -> put(KEY_RULE_PREFIX + k, v) }
        put(KEY_PRICE_JUMP, settings.priceJumpPercent.toString())
        put(KEY_JOINS, settings.joinsPerDay.toString())
        put(KEY_ORDER_LINKS, settings.orderLinks)
        put(KEY_SUPPORT_LINK, settings.supportLink)
        put(KEY_SAMPLE_POST, settings.samplePost)
        put(KEY_TEMPLATE, settings.defaultTemplateId)
        put(KEY_NO_SELF_APPROVAL, settings.noSelfApproval.toString())
        put(KEY_OLLAMA_MODEL, settings.ollamaModel)
    }

    /**
     * Reads stored settings. A missing or unreadable value falls back to its default, and everything is checked again,
     * so a value written past a ceiling by hand is still clamped.
     */
    fun decode(stored: (String) -> String?): AppSettings {
        val ruleValues = RuleField.entries.mapNotNull { f -> stored(KEY_RULE_PREFIX + f.key)?.let { f.key to it } }.toMap()
        val own = (RuleCodec.decode(ruleValues) as? Outcome.Ok)?.value ?: RuleSet()
        val defaults = AppSettings()
        val read = AppSettings(
            newDestinationRules = defaults.newDestinationRules.overlay(own),
            priceJumpPercent = stored(KEY_PRICE_JUMP)?.toIntOrNull() ?: defaults.priceJumpPercent,
            joinsPerDay = stored(KEY_JOINS)?.toIntOrNull() ?: defaults.joinsPerDay,
            orderLinks = stored(KEY_ORDER_LINKS).orEmpty(),
            supportLink = stored(KEY_SUPPORT_LINK).orEmpty(),
            samplePost = stored(KEY_SAMPLE_POST).orEmpty(),
            defaultTemplateId = stored(KEY_TEMPLATE).orEmpty(),
            noSelfApproval = stored(KEY_NO_SELF_APPROVAL)?.toBooleanStrictOrNull() ?: false,
            ollamaModel = stored(KEY_OLLAMA_MODEL).orEmpty(),
        )
        return check(read).settings
    }
}

/** The audit log as CSV for the owner (PLAN.md Sprint 8). */
object AuditCsv {
    private const val HEADER = "id,time_utc,actor,action,subject,detail"
    private val formulaStart = setOf('=', '+', '-', '@', '\t', '\r')

    fun write(entries: List<AuditEntry>): String = buildString {
        append(HEADER).append("\r\n")
        entries.forEach { e ->
            append(listOf(e.id.toString(), e.at.toString(), e.actor, e.action, e.subject, e.detail).joinToString(",") { cell(it) })
            append("\r\n")
        }
    }

    /**
     * One cell: quoted, inner quotes doubled, and a leading formula character neutralised with a quote mark, so a
     * spreadsheet never runs text from the log (group titles and product names reach it) as a formula.
     */
    fun cell(value: String): String {
        val safe = if (value.firstOrNull() in formulaStart) "'$value" else value
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }
}
