package autopost.desktop

import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretName
import autopost.core.secrets.SecretStore

enum class ApiKeyProblem { BAD_API_ID, BAD_API_HASH, NOT_SAVED }

/**
 * The api_id and api_hash the owner made at my.telegram.org. They live only in the secret store (DPAPI) and are never
 * shown again once saved (guardrail 11).
 */
class TelegramApiKeys(private val secrets: SecretStore) {
    fun saved(): Boolean = apiId() != null && apiHash() != null

    fun apiId(): Int? = secret(SecretName.TELEGRAM_API_ID)?.reveal()?.toIntOrNull()

    fun apiHash(): Secret? = secret(SecretName.TELEGRAM_API_HASH)

    fun save(apiId: String, apiHash: String): ApiKeyProblem? {
        val id = apiId.trim()
        val hash = apiHash.trim().lowercase()
        if (id.toIntOrNull()?.takeIf { it > 0 } == null) return ApiKeyProblem.BAD_API_ID
        if (!API_HASH.matches(hash)) return ApiKeyProblem.BAD_API_HASH
        val saved = secrets.put(SecretName.TELEGRAM_API_ID, Secret.of(id)) is Outcome.Ok &&
            secrets.put(SecretName.TELEGRAM_API_HASH, Secret.of(hash)) is Outcome.Ok
        return if (saved) null else ApiKeyProblem.NOT_SAVED
    }

    private fun secret(name: SecretName): Secret? = (secrets.get(name) as? Outcome.Ok)?.value

    private companion object {
        val API_HASH = Regex("[0-9a-f]{32}")
    }
}
