package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import autopost.core.domain.BuildProfile
import autopost.core.domain.DryRunPolicy
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

fun main() {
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
        is InstanceRole.Primary -> role.use { runApp(profile, dryRunForced, activations.asSharedFlow()) { activations.tryEmit(Unit) } }
    }
}

private fun runApp(profile: BuildProfile, dryRunForced: Boolean, activations: SharedFlow<Unit>, requestFocus: () -> Unit) {
    application(exitProcessOnExit = false) {
        val icon = remember { AppIcon() }
        val windowState = rememberWindowState(size = DpSize(960.dp, 640.dp))

        Tray(
            icon = icon,
            tooltip = Strings["tray.tooltip"],
            onAction = { requestFocus() },
            menu = {
                Item(Strings["tray.open"], onClick = { requestFocus() })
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
                HomeScreen(profile = profile, dryRunForced = dryRunForced)
            }
        }
    }
}

@Composable
private fun HomeScreen(profile: BuildProfile, dryRunForced: Boolean) {
    Column(modifier = Modifier.fillMaxSize()) {
        if (dryRunForced) DryRunBanner(profile)
        Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(Strings["home.heading"], style = MaterialTheme.typography.headlineSmall)
            Text(Strings["home.body"], style = MaterialTheme.typography.bodyLarge)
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
