package autopost.desktop

import autopost.core.logging.LogChannel
import autopost.scheduler.DryRunSender
import autopost.scheduler.LiveAccess
import autopost.scheduler.RoutingSender
import autopost.scheduler.Scheduler
import autopost.scheduler.SchedulerPlaces
import autopost.scheduler.SchedulerSetup
import autopost.scheduler.SchedulerStores
import autopost.scheduler.TelegramSender
import autopost.telegram.TelegramPosting
import com.sun.jna.platform.win32.Kernel32
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * Runs the scheduler once a minute while the app is open (PLAN.md Sprints 10 and 11). A post goes live only when its
 * destination is switched live by the owner and [LiveGate] allows this build and account to send for real; every other
 * post goes to the [DryRunSender]. Images are not drawn in the app yet (the Python helper ships with the installer,
 * Sprint 14), so a post with a template is held with "no image".
 */
class SchedulerRunner(private val services: AppServices, telegram: TelegramService?, gate: LiveGate, alertOwner: (String) -> Unit) {
    private val log = services.logs.logger(LogChannel.APP, "scheduler")
    val scheduler: Scheduler = Scheduler(
        SchedulerStores(
            services.posts,
            services.readyPosts,
            services.texts,
            services.products,
            SchedulerPlaces(services.destinations, services.health),
            services.images,
        ),
        RoutingSender(
            dryRun = DryRunSender(services.posts, services.clock) { log.info(it) },
            live = TelegramSender(
                postingFor = { account -> telegram?.readySession(account)?.let { TelegramChatPosting(TelegramPosting(it)) } },
                posts = services.posts,
                clock = services.clock,
            ),
        ),
        images = null,
        SchedulerSetup(
            settings = { services.appSettings.read() },
            captionLimit = { telegram?.captionLimit() ?: autopost.core.domain.PreviewRules.TELEGRAM_CAPTION_LIMIT },
            log = { log.info(it) },
            live = LiveAccess(mayGoLive = { account -> gate.mayGoLive(account) }, sessionReady = { account -> gate.sessionReady(account) }),
            alert = { text ->
                log.warn(text)
                alertOwner(text)
            },
        ),
        services.clock,
    )
    private val awake = KeepAwake()
    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job != null) return
        job = services.scope.launch {
            while (isActive) {
                runCatching { scheduler.tick() }.onFailure { log.warn("Scheduler tick failed: ${it::class.simpleName}") }
                awake.set(runCatching { scheduler.needsAwake() }.getOrDefault(false))
                delay(TICK_MS)
            }
        }
    }

    private companion object {
        const val TICK_MS = 60_000L
    }
}

/**
 * Keeps Windows from sleeping while posts are queued (PLAN.md Sprint 10). The request belongs to one thread, so one
 * thread makes it and clears it. The screen may still turn off.
 */
class KeepAwake {
    private val thread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "keep-awake").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    @Volatile private var on = false

    suspend fun set(wanted: Boolean) {
        if (wanted == on) return
        withContext(thread) {
            val flags = if (wanted) Kernel32.ES_CONTINUOUS or Kernel32.ES_SYSTEM_REQUIRED else Kernel32.ES_CONTINUOUS
            runCatching { Kernel32.INSTANCE.SetThreadExecutionState(flags) }
        }
        on = wanted
    }
}
