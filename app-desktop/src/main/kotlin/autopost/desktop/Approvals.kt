package autopost.desktop

import autopost.ai.ModelPlan
import autopost.ai.WriterSetup
import autopost.core.domain.Action
import autopost.core.domain.Person
import autopost.core.domain.PreviewRules
import autopost.core.domain.TeamPermissions
import autopost.pipeline.PostTextService
import autopost.pipeline.ReadyPostService
import autopost.pipeline.ReadyPostStores
import kotlinx.coroutines.launch
import java.nio.file.Path

/** Who is using the app now. Set by the lock screen; read by every service that logs an action. */
class CurrentPerson {
    @Volatile var value: Person = Person.owner()

    /** The permission check every button press runs (guardrail 8), against the owner's current table. */
    fun can(action: Action, services: AppServices): Boolean = TeamPermissions.allows(value, action, services.team.overrides())
}

/** The post texts and the approval queue, wired to the app's database, settings and Telegram's caption limit. */
class Approvals(private val services: AppServices, telegram: TelegramService?, imagesDir: Path) {
    val postTexts: PostTextService = PostTextService(
        products = services.products,
        texts = services.texts,
        destinations = services.destinations,
        write = { request -> writer().write(request) },
        styleExample = { services.appSettings.read().samplePost },
    )

    val readyPosts: ReadyPostService = ReadyPostService(
        ReadyPostStores(services.products, services.texts, services.readyPosts, services.images, services.destinations),
        postTexts = postTexts,
        settings = { services.appSettings.read() },
        overrides = { services.team.overrides() },
        imagesDir = imagesDir,
        captionLimit = { telegram?.captionLimit() ?: PreviewRules.TELEGRAM_CAPTION_LIMIT },
    )

    /** Built per call, so a model or key changed in Settings is used at once. Keys are read when needed, never kept here. */
    private fun writer() = services.appSettings.read().ollamaModel.let { model ->
        val plan = if (model.isBlank()) ModelPlan(listOf(WriterSetup.GEMINI, WriterSetup.CLAUDE)) else WriterSetup.DEFAULT_PLAN
        WriterSetup.chain(services.secrets, model, plan)
    }
}

/**
 * Runs slow work (database writes, DPAPI, files, the writer) on the IO dispatcher, never on the UI thread (CLAUDE.md),
 * then hands the result back on the UI thread.
 */
class OffUi(private val scope: kotlinx.coroutines.CoroutineScope, private val io: kotlinx.coroutines.CoroutineDispatcher) {
    fun <T> run(work: suspend () -> T, then: (T) -> Unit = {}) {
        scope.launch { then(kotlinx.coroutines.withContext(io) { work() }) }
    }
}

@androidx.compose.runtime.Composable
fun rememberOffUi(services: AppServices): OffUi {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    return androidx.compose.runtime.remember(scope) { OffUi(scope, services.io) }
}
