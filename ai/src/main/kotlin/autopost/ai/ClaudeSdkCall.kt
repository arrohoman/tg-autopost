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
class ClaudeSdkCall(private val io: CoroutineDispatcher = Dispatchers.IO) : ClaudeCall {
    override suspend fun complete(apiKey: Secret, model: String, system: String, user: String): Outcome<String, WriterError> =
        withContext(io) {
            val client = AnthropicOkHttpClient.builder().apiKey(apiKey.reveal()).timeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build()
            try {
                val params = MessageCreateParams.builder()
                    .model(model)
                    .maxTokens(MAX_TOKENS)
                    .system(system)
                    .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
                    .addUserMessage(user)
                    .build()
                val message = client.messages().create(params)
                if (message.stopReason().orElse(null) == StopReason.REFUSAL) {
                    return@withContext Outcome.Err(WriterError.Refused("Claude declined to write this post"))
                }
                val text = message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
                if (text.isBlank()) Outcome.Err(WriterError.BadAnswer("Claude sent no text")) else Outcome.Ok(text)
            } catch (e: AnthropicException) {
                // The kind only: an exception message could carry a request detail.
                Outcome.Err(WriterError.Unreachable("Claude: ${e::class.simpleName}"))
            } finally {
                client.close()
            }
        }

    private companion object {
        const val MAX_TOKENS = 4_000L
        const val TIMEOUT_SECONDS = 90L
    }
}
