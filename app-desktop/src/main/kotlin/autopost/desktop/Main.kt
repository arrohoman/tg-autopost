package autopost.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import autopost.core.domain.BuildProfile
import autopost.core.domain.DryRunPolicy
import autopost.core.domain.Person
import autopost.core.logging.LogChannel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.nio.file.Files
import java.time.Clock
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (SELF_CHECK_ARG in args) exitProcess(selfCheck())
    if (REMOVE_SESSIONS_ARG in args) exitProcess(removeSessionsCommand())
    val profile = BuildProfile.parse(System.getProperty(BuildProfile.SYSTEM_PROPERTY))
    val dryRunForced = DryRunPolicy.isForced(profile, System.getenv())
    val baseDir = AppDirs.baseDir(
        profile = profile,
        environment = System.getenv(),
        override = System.getProperty(AppDirs.DATA_DIR_PROPERTY),
        userHome = System.getProperty("user.home"),
    )

    val activations = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    when (val role = SingleInstance.acquire(baseDir) { activations.tryEmit(Unit) }) {
        // The first copy has been asked to come forward; this copy just ends.
        is InstanceRole.Secondary -> return
        is InstanceRole.Primary -> role.use { runPrimary(profile, dryRunForced, AppPaths(baseDir), activations) }
    }
}

private const val SELF_CHECK_ARG = "--self-check"
private const val REMOVE_SESSIONS_ARG = "--remove-all-sessions"

private fun removeSessionsCommand(): Int {
    val profile = BuildProfile.parse(System.getProperty(BuildProfile.SYSTEM_PROPERTY))
    val baseDir = AppDirs.baseDir(
        profile = profile,
        environment = System.getenv(),
        override = System.getProperty(AppDirs.DATA_DIR_PROPERTY),
        userHome = System.getProperty("user.home"),
    )
    return removeSessionsCommand(AppEnvironment(AppPaths(baseDir), profile, Clock.systemUTC(), platformProtector()))
}

/**
 * Starts the real services on a throwaway folder and stops, with no window: exit 0 when the
 * packaged app can create its DPAPI key and open its encrypted database. CI runs this on the MSI build.
 */
private fun selfCheck(): Int {
    val dir = Files.createTempDirectory("autopost-self-check")
    return try {
        when (val result = startUp(AppPaths(dir), Clock.systemUTC(), platformProtector())) {
            is StartupResult.Ready -> {
                result.services.close()
                if (tdlibSelfCheck()) 0 else 2
            }
            is StartupResult.Failed -> 1
        }
    } finally {
        dir.toFile().deleteRecursively()
    }
}

/** When the build bundles tdjson.dll, it must load and be the pinned version. */
private fun tdlibSelfCheck(): Boolean {
    val dir = System.getProperty("compose.application.resources.dir")?.let { java.nio.file.Path.of(it) }
    if (dir == null || !Files.isRegularFile(dir.resolve("tdjson.dll"))) return true
    val engine = (loadBundledTdjson() as? autopost.core.domain.Outcome.Ok)?.value ?: return false
    engine.execute("""{"@type":"setLogVerbosityLevel","new_verbosity_level":0}""")
    val reply = engine.execute("""{"@type":"getOption","name":"version"}""").orEmpty()
    return reply.contains("\"${autopost.telegram.TdlibPin.VERSION}\"")
}

/** A run that ended without closing (a crash, a power cut): the owner is told, and the audit log keeps it. */
private fun noticeUncleanStop(services: AppServices, marker: RunMarker, bot: BotRunner?) {
    if (!marker.startAndCheck()) return
    services.audit.append("app", "app.restarted_after_stop", "app")
    bot?.alertOwner(Strings["app.restartedAfterStop"])
}

/** This copy holds the single-instance lock: start the services, show the window, and shut everything down after. */
private fun runPrimary(profile: BuildProfile, dryRunForced: Boolean, paths: AppPaths, activations: MutableSharedFlow<Unit>) {
    val startup = startUp(paths, Clock.systemUTC(), platformProtector())
    val services = (startup as? StartupResult.Ready)?.services
    if (services == null) {
        // The start failed: show the reason, with nothing else running.
        val parts = AppParts(null, null, null, CurrentPerson(), Runners(null, null, LiveGate(profile, null)))
        runApp(AppLaunch(profile, dryRunForced, startup, paths, parts), activations.asSharedFlow()) { activations.tryEmit(Unit) }
        return
    }
    installCrashLogging(services)
    // A verified update that waits is installed now, after a backup; the app closes and the installer takes over.
    if (UpdateRunner.installPending(services, paths, BackupSettings(services, paths))) {
        services.close()
        return
    }
    val telegram = TelegramService(profile, paths.telegram, services, appVersion()).also { it.resumeSignedInAccounts() }
    val parts = startParts(profile, paths, services, telegram)
    val marker = RunMarker(paths.base.resolve("running.marker"))
    noticeUncleanStop(services, marker, parts.runners.bot)
    try {
        runApp(AppLaunch(profile, dryRunForced, startup, paths, parts), activations.asSharedFlow()) { activations.tryEmit(Unit) }
    } finally {
        marker.cleanExit()
        telegram.close()
        services.close()
    }
}

/** Starts everything that runs beside the window: the services each page uses and the background runners. */
private fun startParts(profile: BuildProfile, paths: AppPaths, services: AppServices, telegram: TelegramService): AppParts {
    val current = CurrentPerson()
    val backups = BackupSettings(services, paths)
    val ready = CachedFlag { Readiness.complete(services, telegram, backups, HelperFiles.present()) }
    val gate = LiveGate(profile, telegram) { ready.get() }
    val communities = CommunityService(services, telegram, { current.value }, { gate.mayGoLive() }).also { it.watchReviewDates() }
    val approvals = Approvals(services, telegram, paths.images)
    val bot = BotRunner(services, approvals, profile).also { it.restart() }
    val schedule = SchedulerRunner(services, telegram, gate) { text -> bot.alertOwner(text) }.also { it.start() }
    startResults(services, telegram)
    BackupRunner(services, backups) { text -> bot.alertOwner(text) }.start()
    if (profile == BuildProfile.RELEASE) UpdateRunner(services, paths).start()
    return AppParts(telegram, communities, approvals, current, Runners(bot, schedule, gate))
}

/** Results of live posts and the inbox (Sprint 13): reads only, paced, never sends. */
private fun startResults(services: AppServices?, telegram: TelegramService?) {
    if (services != null && telegram != null) ResultsRunner(services, telegram).start()
}

private fun installCrashLogging(services: AppServices) {
    val crashLog = services.logs.logger(LogChannel.APP, "crash")
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        crashLog.error("Uncaught error on thread ${thread.name}", error)
        previous?.uncaughtException(thread, error)
    }
}

/** What main() worked out before the UI starts. */
internal class AppLaunch(
    val profile: BuildProfile,
    val dryRunForced: Boolean,
    val startup: StartupResult,
    val paths: AppPaths,
    val parts: AppParts,
) {
    val telegram: TelegramService? get() = parts.telegram
    val communities: CommunityService? get() = parts.communities
    val approvals: Approvals? get() = parts.approvals
    val current: CurrentPerson get() = parts.current
    val bot: BotRunner? get() = parts.runners.bot
    val schedule: SchedulerRunner? get() = parts.runners.schedule
    val gate: LiveGate get() = parts.runners.gate
}

/** The services built once the database is open. */
internal class AppParts(
    val telegram: TelegramService?,
    val communities: CommunityService?,
    val approvals: Approvals?,
    val current: CurrentPerson,
    val runners: Runners,
)

/** What runs in the background: the approval bot, the scheduler, and the live gate they share. */
internal class Runners(val bot: BotRunner?, val schedule: SchedulerRunner?, val gate: LiveGate)

private fun runApp(launch: AppLaunch, activations: SharedFlow<Unit>, requestFocus: () -> Unit) {
    val profile = launch.profile
    val startup = launch.startup
    application(exitProcessOnExit = false) {
        val icon = remember { AppIcon() }
        val windowState = rememberWindowState(size = startSize())
        val services = (startup as? StartupResult.Ready)?.services
        var locked by remember { mutableStateOf(services?.pinLock?.isPinSet() == true) }
        var pinSet by remember { mutableStateOf(services?.pinLock?.isPinSet() == true) }
        var person by remember { mutableStateOf(Person.owner()) }

        Tray(
            icon = icon,
            tooltip = Strings["tray.tooltip"],
            onAction = { requestFocus() },
            menu = {
                Item(Strings["tray.open"], onClick = { requestFocus() })
                if (pinSet) Item(Strings["lock.now"], onClick = { locked = true })
                Item(Strings["tray.quit"], onClick = ::exitApplication)
            },
        )

        Window(
            onCloseRequest = ::exitApplication,
            state = windowState,
            title = if (profile == BuildProfile.DEV) Strings["window.title.dev"] else Strings["window.title"],
            icon = icon,
        ) {
            LaunchedEffect(Unit) {
                window.minimumSize = java.awt.Dimension(MIN_WIDTH, MIN_HEIGHT)
                activations.collect {
                    windowState.isMinimized = false
                    window.bringToFront()
                }
            }
            AppTheme {
                when {
                    startup is StartupResult.Failed -> StartupErrorScreen(startup.messageKey, launch.paths.logs.toString())
                    services == null -> Unit
                    locked -> LockScreen(services, onUnlocked = {
                        launch.current.value = it
                        person = it
                        locked = false
                    })
                    else -> HomeScreen(
                        launch = launch,
                        services = services,
                        person = person,
                        pinSet = pinSet,
                        onPinSaved = { pinSet = true },
                        onLock = { locked = true },
                    )
                }
            }
        }
    }
}

private const val MIN_WIDTH = 1040
private const val MIN_HEIGHT = 640

/** 1280 by 820, or smaller so the whole window fits on a small screen above the taskbar. */
private fun startSize(): DpSize {
    val free = runCatching { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }.getOrNull()
    val width = free?.width?.minus(SCREEN_MARGIN)?.coerceAtMost(START_WIDTH) ?: START_WIDTH
    val height = free?.height?.minus(SCREEN_MARGIN)?.coerceAtMost(START_HEIGHT) ?: START_HEIGHT
    return DpSize(width.dp, height.dp)
}

private const val START_WIDTH = 1280
private const val START_HEIGHT = 820
private const val SCREEN_MARGIN = 24
