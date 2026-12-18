package autopost.desktop

import autopost.core.domain.BuildProfile
import autopost.core.domain.Outcome
import autopost.telegram.TdJsonEngine
import autopost.telegram.TdLoadError
import kotlinx.coroutines.runBlocking
import java.time.Clock
import kotlin.io.path.exists

/** Exit codes of `autopost.exe --remove-all-sessions`. */
object RemoveSessionsExit {
    const val DONE = 0
    const val START_FAILED = 1

    /** At least one account could not be signed out, so nothing was deleted for it. */
    const val SOME_KEPT = 3

    /** The app is open. Close it first. */
    const val APP_RUNNING = 4
}

/** What the app was started with: its folders, the build profile, the clock and Windows data protection. */
class AppEnvironment(val paths: AppPaths, val profile: BuildProfile, val clock: Clock, val protector: autopost.core.secrets.DataProtector?)

/**
 * Signs every account out on Telegram and deletes its session files and key, with no window. The uninstaller
 * offers this before it removes the app (Sprint 15 wires the prompt). On a PC where the app was never set up it
 * does nothing and creates nothing. Accounts that cannot be signed out are kept, never half-deleted, and the
 * exit code says so.
 */
fun removeAllSessions(
    env: AppEnvironment,
    loadEngine: () -> Outcome<TdJsonEngine, TdLoadError> = ::loadBundledTdjson,
    report: (String) -> Unit = ::println,
): Int {
    val paths = env.paths
    if (!paths.database.database.exists()) {
        report("Nothing to remove: the app was never set up here.")
        return RemoveSessionsExit.DONE
    }
    val services = (startUp(paths, env.clock, env.protector) as? StartupResult.Ready)?.services
    if (services == null) {
        report("The app's data could not be opened, so nothing was removed.")
        return RemoveSessionsExit.START_FAILED
    }
    return services.use {
        TelegramService(env.profile, paths.telegram, it, appVersion(), loadEngine).use { telegram ->
            val results = runBlocking { telegram.removeAllAccounts(allowWithoutLogout = false) }
            results.forEach { (id, result) -> report("Account $id: $result") }
            if (results.values.all { r -> r is RemoveResult.Removed }) RemoveSessionsExit.DONE else RemoveSessionsExit.SOME_KEPT
        }
    }
}

/**
 * The whole `--remove-all-sessions` command. The check for an existing database comes before the single-instance
 * lock, because taking the lock creates the data folder, and this command must create nothing on a PC where the app
 * was never set up. It refuses while the app is open, because the open app holds the session files.
 */
fun removeSessionsCommand(
    env: AppEnvironment,
    loadEngine: () -> Outcome<TdJsonEngine, TdLoadError> = ::loadBundledTdjson,
    report: (String) -> Unit = ::println,
): Int {
    if (!env.paths.database.database.exists()) {
        report("Nothing to remove: the app was never set up here.")
        return RemoveSessionsExit.DONE
    }
    return when (val role = SingleInstance.acquire(env.paths.base) {}) {
        is InstanceRole.Secondary -> {
            report("autopost is open. Close it, then run this again.")
            RemoveSessionsExit.APP_RUNNING
        }
        is InstanceRole.Primary -> role.use { removeAllSessions(env, loadEngine, report) }
    }
}
