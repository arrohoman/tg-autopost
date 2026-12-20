package autopost.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ListAlt
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import autopost.core.domain.Action
import autopost.core.domain.BuildProfile
import autopost.core.domain.Person
import autopost.core.domain.Role
import autopost.core.domain.TeamPermissions
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The pages in the sidebar, each shown only to someone whose role allows its [action]. */
enum class HomeTab(val action: Action, val icon: ImageVector, val bottom: Boolean = false) {
    DASHBOARD(Action.VIEW_QUEUE, Icons.Outlined.Dashboard),
    QUEUE(Action.VIEW_QUEUE, Icons.Outlined.Inbox),
    SCHEDULE(Action.VIEW_QUEUE, Icons.Outlined.CalendarMonth),
    COMMUNITIES(Action.MANAGE_DESTINATIONS, Icons.Outlined.Groups),
    FIND(Action.FIND_GROUPS, Icons.Outlined.TravelExplore),
    PRODUCTS(Action.VIEW_QUEUE, Icons.Outlined.Inventory2),
    INBOX(Action.HANDLE_INBOX, Icons.Outlined.Forum),
    CAMPAIGNS(Action.VIEW_QUEUE, Icons.Outlined.Campaign),
    ACCOUNTS(Action.MANAGE_ACCOUNTS, Icons.AutoMirrored.Outlined.Send),
    AUDIT(Action.VIEW_AUDIT, Icons.AutoMirrored.Outlined.ListAlt),
    SETTINGS(Action.EDIT_SETTINGS, Icons.Outlined.Settings, bottom = true),
}

/** The signed-in window: sidebar on the left, a slim top bar, and the chosen page. */
@Composable
internal fun HomeScreen(
    launch: AppLaunch,
    services: AppServices,
    person: Person,
    pinSet: Boolean,
    onPinSaved: () -> Unit,
    onLock: () -> Unit,
) {
    var version by remember { mutableStateOf(0) }
    val overrides = remember(person, version) { services.team.overrides() }
    val tabs = HomeTab.entries.filter { TeamPermissions.allows(person, it.action, overrides) }
    var tab by remember(person) { mutableStateOf(tabs.firstOrNull()) }
    var waiting by remember { mutableStateOf(0) }
    var liveGroups by remember { mutableStateOf(0) }
    var showPinDialog by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(person) {
        while (true) {
            withContext(services.io) {
                waiting = services.readyPosts.waiting().size
                liveGroups = services.destinations.list().count { !it.dryRun }
            }
            delay(REFRESH_MS)
        }
    }

    Row(modifier = Modifier.fillMaxSize().background(LocalStatusColors.current.canvas)) {
        Sidebar(tabs, tab, waiting) { tab = it }
        Column(modifier = Modifier.fillMaxSize()) {
            TopBar(
                launch = launch,
                person = person,
                liveGroups = liveGroups,
                pinSet = pinSet,
                onChangePin = { showPinDialog = true },
                onLock = onLock,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            notice?.let {
                Row(modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.weight(1f)) { Banner(it, tone = Tone.SUCCESS) }
                    TextButton(onClick = { notice = null }) { Text(Strings["notice.close"]) }
                }
            }
            Box(modifier = Modifier.fillMaxSize()) {
                PageFor(tab, launch, services, person, pinSet) { version++ }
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
private fun PageFor(tab: HomeTab?, launch: AppLaunch, services: AppServices, person: Person, pinSet: Boolean, onChanged: () -> Unit) {
    val telegram = launch.telegram
    val communities = launch.communities
    when (tab) {
        HomeTab.DASHBOARD -> DashboardSection(services, person)
        HomeTab.QUEUE -> launch.approvals?.let { QueueSection(it, services, person) }
        HomeTab.SCHEDULE -> launch.schedule?.let { ScheduleSection(it, services, person) }
        HomeTab.COMMUNITIES -> if (telegram != null && communities != null) {
            val requests =
                remember(person) { GroupSearchService(services, telegram, { person }, buildMaySend = { launch.gate.buildMaySend() }) }
            CompositionLocalProvider(LocalAdminRequests provides requests) { CommunitiesSection(communities, telegram) }
        }
        HomeTab.FIND -> telegram?.let { FindGroupsSection(services, it, person) }
        HomeTab.PRODUCTS -> ProductsSection(services, person)
        HomeTab.INBOX -> telegram?.let { InboxSection(services, it, person, launch.gate) }
        HomeTab.CAMPAIGNS -> CampaignsSection(services, person)
        HomeTab.ACCOUNTS -> telegram?.let { AccountsSection(it) }
        HomeTab.AUDIT -> AuditSection(services, person)
        HomeTab.SETTINGS -> SettingsSection(services, person, pinSet, launch.bot, InstallParts(launch.paths, launch.telegram), onChanged)
        null -> EmptyState(Icons.Outlined.Lock, Strings["home.nothing.title"], Strings["home.nothing"])
    }
}

@Composable
private fun Sidebar(tabs: List<HomeTab>, selected: HomeTab?, waiting: Int, onSelect: (HomeTab) -> Unit) {
    Column(
        modifier = Modifier.width(SIDEBAR_WIDTH).fillMaxHeight().background(LocalStatusColors.current.sidebar).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Outlined.WifiTethering,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text("autopost", style = MaterialTheme.typography.titleMedium)
        }
        tabs.filterNot { it.bottom }.forEach { t -> NavItem(t, t == selected, if (t == HomeTab.QUEUE) waiting else 0) { onSelect(t) } }
        Spacer(Modifier.weight(1f))
        tabs.filter { it.bottom }.forEach { t -> NavItem(t, t == selected, 0) { onSelect(t) } }
    }
}

@Composable
private fun NavItem(tab: HomeTab, selected: Boolean, count: Int, onClick: () -> Unit) {
    val status = LocalStatusColors.current
    Row(
        modifier = Modifier.fillMaxWidth().height(36.dp).clip(MaterialTheme.shapes.medium)
            .then(if (selected) Modifier.background(status.infoBg) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val color = if (selected) status.infoFg else MaterialTheme.colorScheme.onSurfaceVariant
        Icon(tab.icon, contentDescription = null, tint = color, modifier = Modifier.size(18.dp))
        Text(
            Strings["tabs.${tab.name.lowercase()}"],
            style = MaterialTheme.typography.labelLarge,
            color = color,
            modifier = Modifier.weight(1f),
        )
        if (count > 0) {
            Box(
                modifier = Modifier.clip(
                    MaterialTheme.shapes.extraLarge,
                ).background(MaterialTheme.colorScheme.secondary).padding(horizontal = 7.dp, vertical = 1.dp),
            ) { Text(count.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondary) }
        }
    }
}

@Composable
private fun TopBar(launch: AppLaunch, person: Person, liveGroups: Int, pinSet: Boolean, onChangePin: () -> Unit, onLock: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().height(52.dp).background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ModeBadge(launch, liveGroups)
        if (launch.dryRunForced) {
            Text(
                Strings[if (launch.profile == BuildProfile.DEV) "banner.dryRun.dev" else "banner.dryRun"],
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        Box {
            Row(
                modifier = Modifier.clip(MaterialTheme.shapes.medium).clickable { menu = true }.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Initials(person.name)
                Column {
                    Text(person.name, style = MaterialTheme.typography.labelLarge)
                    Text(
                        Strings["role.${person.role.name}"],
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (person.role == Role.OWNER) {
                    DropdownMenuItem(
                        text = { Text(if (pinSet) Strings["pin.change"] else Strings["pin.set"]) },
                        leadingIcon = { Icon(Icons.Outlined.Key, contentDescription = null) },
                        onClick = {
                            menu = false
                            onChangePin()
                        },
                    )
                }
                if (pinSet) {
                    DropdownMenuItem(
                        text = { Text(Strings["lock.now"]) },
                        leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                        onClick = {
                            menu = false
                            onLock()
                        },
                    )
                }
            }
        }
    }
}

/** Says at a glance whether anything can reach Telegram for real (guardrail 12). */
@Composable
private fun ModeBadge(launch: AppLaunch, liveGroups: Int) {
    when {
        launch.profile == BuildProfile.DEV -> StatusBadge(Strings["mode.testServer"], Tone.WARNING, Icons.Outlined.Science)
        launch.dryRunForced || liveGroups == 0 -> StatusBadge(Strings["mode.dryRun"], Tone.WARNING, Icons.Outlined.Science)
        else -> StatusBadge(Strings.format("mode.live", liveGroups), Tone.SUCCESS, Icons.Outlined.WifiTethering)
    }
}

private val SIDEBAR_WIDTH = 212.dp
private const val REFRESH_MS = 30_000L
