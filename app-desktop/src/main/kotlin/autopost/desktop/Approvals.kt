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
