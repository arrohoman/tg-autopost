package autopost.core.secrets

/**
 * Removes secrets and personal data from text before it is written to a log, crash report or
 * support bundle (CLAUDE.md guardrail 11). Known secret values are replaced exactly; patterns catch
 * phone numbers, bot tokens, API keys, long hex keys and `name=value` pairs with secret-like names.
 */
class Redactor(private val registry: SecretRegistry = SecretRegistry.process) {
    fun redact(text: String): String {
        var out = text
        for (value in registry.snapshot()) {
            if (out.contains(value)) out = out.replace(value, SECRET)
        }
        for ((pattern, replacement) in RULES) {
            out = pattern.replace(out, replacement)
        }
        return out
    }

    companion object {
        const val SECRET: String = "[secret]"
        const val PHONE: String = "[phone]"

        private val RULES: List<Pair<Regex, String>> = listOf(
            // Telegram bot token: <bot id>:<35 chars>
            Regex("""\b\d{6,12}:[A-Za-z0-9_-]{30,}""") to "[bot-token]",
            // Authorization headers
            Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/-]+=*""") to "$1 $SECRET",
            // Provider keys: Anthropic, OpenAI-style, Google, Meta
            Regex("""\bsk-ant-[A-Za-z0-9_-]{10,}""") to SECRET,
            Regex("""\bsk-[A-Za-z0-9_-]{20,}""") to SECRET,
            Regex("""\bAIza[0-9A-Za-z_-]{30,}""") to SECRET,
            Regex("""\bEAA[A-Za-z0-9]{20,}""") to SECRET,
            // name=value or "name": "value" where the name says it is secret
            Regex(
                """(?i)(["']?\b(?:api[_-]?hash|api[_-]?key|access[_-]?token|refresh[_-]?token|bot[_-]?token|token|""" +
                    """secret|password|passwd|passphrase|pin|hexkey|key|database[_-]?key|encryption[_-]?key)""" +
                    """\b["']?\s*[:=]\s*["']?)([^\s"',;&}]+)""",
            ) to "$1$SECRET",
            // Phone numbers next to a label, with or without a leading +
            Regex("""(?i)(\bphone(?:[_ -]?number)?\b["']?\s*[:=]?\s*["']?)[+(]?\d[\d ().-]{5,18}\d""") to "$1$PHONE",
            // International phone numbers: +<country><number>
            Regex("""(?<![\w+])\+\d[\d ().-]{6,18}\d""") to PHONE,
            // Long hex strings (api_hash is 32 hex characters; keys are longer)
            Regex("""\b[0-9a-fA-F]{32,}\b""") to SECRET,
        )
    }
}
