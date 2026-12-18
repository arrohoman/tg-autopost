package autopost.ai

import autopost.core.domain.Outcome
import autopost.core.secrets.Secret
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.errors.AnthropicException
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration

/** The real Claude call, through the official Anthropic Java SDK. Low effort: a short post needs little thinking. */
class ClaudeSdkCall(
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Only for tests: a local fake server. Null is Anthropic's own address. */
    private val baseUrl: String? = null,
) : ClaudeCall {
    override suspend fun complete(apiKey: Secret, model: String, system: String, user: String): Outcome<String, WriterError> =
        withContext(io) {
            val builder = AnthropicOkHttpClient.builder().apiKey(apiKey.reveal()).timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .maxRetries(MAX_RETRIES)
            // Always a fixed address: a setting in the environment never sends the key anywhere else (guardrail 11).
            builder.baseUrl(baseUrl ?: ANTHROPIC_API)
            val client = builder.build()
            try {
                val params = MessageCreateParams.builder()
                    .model(model)
                    .maxTokens(MAX_TOKENS)
                    .system(system)
                    .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
                    .addUserMessage(user)
                    .build()
                val message = client.messages().create(params)
                val text = message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
                when {
                    message.stopReason().orElse(
                        null,
                    ) == StopReason.REFUSAL -> Outcome.Err(WriterError.Refused("Claude declined to write this post"))
                    message.stopReason().orElse(
                        null,
                    ) == StopReason.MAX_TOKENS -> Outcome.Err(WriterError.BadAnswer("Claude's answer was cut off"))
                    text.isBlank() -> Outcome.Err(WriterError.BadAnswer("Claude sent no text"))
                    else -> Outcome.Ok(text)
                }
            } catch (e: AnthropicException) {
                // The kind only: an exception message could carry a request detail.
                Outcome.Err(WriterError.Unreachable("Claude: ${e::class.simpleName}"))
            } catch (
                @Suppress("TooGenericExceptionCaught") e: RuntimeException,
            ) {
                // Anything else is still a typed error, never an exception across the module, and still the kind only.
                Outcome.Err(WriterError.Unreachable("Claude: ${e::class.simpleName}"))
            } finally {
                client.close()
            }
        }

    private companion object {
        const val MAX_TOKENS = 4_000L
        const val TIMEOUT_SECONDS = 90L
        const val MAX_RETRIES = 1
        const val ANTHROPIC_API = "https://api.anthropic.com"
    }
}
