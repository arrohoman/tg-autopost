package autopost.ai

import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretName
import autopost.core.secrets.SecretStore

/**
 * Builds the writer chain. Cloud keys come only from the secret store (PLAN.md Sprint 7 acceptance, CLAUDE.md guardrail
 * 11): there is no key parameter, environment variable or settings field. Each key is read when a draft is written and
 * not kept, so a key the owner removes stops being used at once.
 */
object WriterSetup {
    const val OLLAMA = "ollama"
    const val GEMINI = "gemini"
    const val CLAUDE = "claude"

    /** Ollama first; the cloud writers are fallbacks and are skipped when no key is stored. */
    val DEFAULT_PLAN = ModelPlan(listOf(OLLAMA, GEMINI, CLAUDE))

    fun chain(
        secrets: SecretStore,
        ollamaModel: String,
        plan: ModelPlan = DEFAULT_PLAN,
        http: HttpPost = JdkHttpPost(),
        claude: ClaudeCall = ClaudeSdkCall(),
    ): WriterChain = WriterChain(
        mapOf(
            OLLAMA to OllamaWriter(http, ollamaModel),
            GEMINI to GeminiWriter(http, keyFrom(secrets, GEMINI)),
            CLAUDE to ClaudeWriter(claude, keyFrom(secrets, CLAUDE)),
        ),
        plan,
    )

    /** An unreadable key counts as no key: the writer is skipped, and the key is never put into an error message. */
    fun keyFrom(secrets: SecretStore, provider: String): () -> Secret? = {
        when (val r = secrets.get(SecretName.cloudAiKey(provider))) {
            is Outcome.Ok -> r.value
            is Outcome.Err -> null
        }
    }
}
