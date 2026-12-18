package autopost.core.secrets

import java.util.concurrent.ConcurrentHashMap

/**
 * Every secret value the app has loaded, so [Redactor] can strip exact matches from any text.
 * Values shorter than [MIN_LENGTH] are skipped: redacting them would mangle ordinary words.
 */
class SecretRegistry {
    private val values: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun register(value: String) {
        if (value.length >= MIN_LENGTH) values += value
    }

    /** Longest first, so a secret that contains another is replaced whole. */
    fun snapshot(): List<String> = values.sortedByDescending { it.length }

    companion object {
        const val MIN_LENGTH: Int = 6

        /** The registry for this process. Tests make their own. */
        val process: SecretRegistry = SecretRegistry()
    }
}
