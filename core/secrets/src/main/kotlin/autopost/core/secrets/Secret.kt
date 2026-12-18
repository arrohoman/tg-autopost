package autopost.core.secrets

import java.security.MessageDigest

/**
 * A secret value (token, key, password). Its [toString] is masked so it cannot leak through string
 * templates, logs or exceptions, and every value is registered with [SecretRegistry] so the log
 * redactor removes it even if it reaches a log some other way.
 *
 * Not a data class on purpose: no generated toString, equals or copy.
 */
class Secret private constructor(private val value: String) {
    /** The plain value, for the one call that needs it. Never log or display the result. */
    fun reveal(): String = value

    fun sameValueAs(other: Secret): Boolean =
        MessageDigest.isEqual(value.toByteArray(Charsets.UTF_8), other.value.toByteArray(Charsets.UTF_8))

    override fun toString(): String = MASK

    companion object {
        const val MASK: String = "Secret(****)"

        fun of(value: String, registry: SecretRegistry = SecretRegistry.process): Secret {
            require(value.isNotEmpty()) { "A secret cannot be empty." }
            registry.register(value)
            return Secret(value)
        }
    }
}
