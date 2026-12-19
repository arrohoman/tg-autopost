package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import autopost.core.domain.Action
import autopost.core.domain.BuildProfile
import autopost.core.domain.DryRunPolicy
import autopost.core.domain.Person
import autopost.core.domain.Role
import autopost.core.domain.TeamPermissions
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
    services?.let { installCrashLogging(it) }
    val telegram = services?.let { TelegramService(profile, paths.telegram, it, appVersion()).also { t -> t.resumeSignedInAccounts() } }
    val current = CurrentPerson()
    val communities = if (services != null && telegram != null) {
        CommunityService(services, telegram, { current.value }, { LiveGate(profile, telegram).mayGoLive() }).also { it.watchReviewDates() }
    } else {
        null
    }
    val approvals = services?.let { Approvals(it, telegram, paths.images) }
    val bot = if (services != null && approvals != null) BotRunner(services, approvals, profile).also { it.restart() } else null
    val gate = LiveGate(profile, telegram)
    val schedule = services?.let { SchedulerRunner(it, telegram, gate) { text -> bot?.alertOwner(text) }.also { r -> r.start() } }
    val marker = RunMarker(paths.base.resolve("running.marker"))
    services?.let { noticeUncleanStop(it, marker, bot) }
    try {
        val parts = AppParts(telegram, communities, approvals, current, Runners(bot, schedule, gate))
        runApp(AppLaunch(profile, dryRunForced, startup, paths, parts), activations.asSharedFlow()) {
            activations.tryEmit(Unit)
        }
    } finally {
        marker.cleanExit()
        telegram?.close()
        services?.close()
    }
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
private class AppLaunch(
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
private class AppParts(
    val telegram: TelegramService?,
    val communities: CommunityService?,
    val approvals: Approvals?,
    val current: CurrentPerson,
    val runners: Runners,
)

/** What runs in the background: the approval bot, the scheduler, and the live gate they share. */
private class Runners(val bot: BotRunner?, val schedule: SchedulerRunner?, val gate: LiveGate)

/** The home tabs, each shown only to someone whose role allows its [action]. */
private enum class HomeTab(val action: Action) {
    QUEUE(Action.VIEW_QUEUE),
    SCHEDULE(Action.VIEW_QUEUE),
    ACCOUNTS(Action.MANAGE_ACCOUNTS),
    COMMUNITIES(Action.MANAGE_DESTINATIONS),
    AUDIT(Action.VIEW_AUDIT),
    SETTINGS(Action.EDIT_SETTINGS),
}

private fun runApp(launch: AppLaunch, activations: SharedFlow<Unit>, requestFocus: () -> Unit) {
    val profile = launch.profile
    val startup = launch.startup
    application(exitProcessOnExit = false) {
        val icon = remember { AppIcon() }
        val windowState = rememberWindowState(size = DpSize(960.dp, 640.dp))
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
                activations.collect {
                    windowState.isMinimized = false
                    window.bringToFront()
                }
            }
            MaterialTheme {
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

@Composable
private fun HomeScreen(
    launch: AppLaunch,
    services: AppServices,
    person: Person,
    pinSet: Boolean,
    onPinSaved: () -> Unit,
    onLock: () -> Unit,
) {
    var showPinDialog by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var version by remember { mutableStateOf(0) }
    val overrides = remember(person, version) { services.team.overrides() }
    val tabs = HomeTab.entries.filter { TeamPermissions.allows(person, it.action, overrides) }
    var tab by remember(person) { mutableStateOf(tabs.firstOrNull()) }
    val telegram = launch.telegram
    val communities = launch.communities
    val approvals = launch.approvals
    Column(modifier = Modifier.fillMaxSize()) {
        if (launch.dryRunForced) DryRunBanner(launch.profile)
        Column(
            modifier = Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(Strings["home.heading"], style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(Strings.format("home.signedInAs", person.name, Strings["role.${person.role.name}"]))
                if (pinSet) TextButton(onClick = onLock) { Text(Strings["lock.now"]) }
            }
            if (person.role == Role.OWNER) {
                OutlinedButton(onClick = { showPinDialog = true }) {
                    Text(if (pinSet) Strings["pin.change"] else Strings["pin.set"])
                }
            }
            notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                tabs.forEach { t ->
                    if (t == tab) {
                        Button(onClick = {}) { Text(Strings["tabs.${t.name.lowercase()}"]) }
                    } else {
                        OutlinedButton(onClick = { tab = t }) { Text(Strings["tabs.${t.name.lowercase()}"]) }
                    }
                }
            }
            when (tab) {
                HomeTab.QUEUE -> approvals?.let { QueueSection(it, services, person) }
                HomeTab.SCHEDULE -> launch.schedule?.let { ScheduleSection(it, services, person) }
                HomeTab.ACCOUNTS -> telegram?.let { AccountsSection(it) }
                HomeTab.COMMUNITIES -> if (telegram != null && communities != null) CommunitiesSection(communities, telegram)
                HomeTab.AUDIT -> AuditSection(services, person)
                HomeTab.SETTINGS -> SettingsSection(services, person, pinSet, launch.bot) { version++ }
                null -> Text(Strings["home.nothing"])
            }
        }
    }
    if (showPinDialog) {
        PinDialog(services.pinLock, services.io, changing = pinSet) { saved ->
            showPinDialog = false
            if (saved) {
                services.log.info("App PIN saved")
                notice = Strings["pin.dialog.done"]
                onPinSaved()
            }
        }
    }
}

@Composable
private fun DryRunBanner(profile: BuildProfile) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
            Text(Strings["banner.dryRun"], color = MaterialTheme.colorScheme.onTertiaryContainer)
            if (profile == BuildProfile.DEV) {
                Text(
                    Strings["banner.dryRun.dev"],
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
