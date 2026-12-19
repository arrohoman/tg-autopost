package autopost.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import autopost.core.data.Post
import autopost.core.domain.Action
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import autopost.core.domain.PlannedSlot
import autopost.core.domain.PostState
import autopost.core.domain.TeamPermissions
import autopost.scheduler.ScheduleRefusal
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The calendar (PLAN.md Sprint 10): the next days' posts by day, the posts that wait for a person (missed or held), and
 * a test run that shows what the planner would add now without saving anything. Everything here is dry run until
 * Sprint 11; the banner at the top says so.
 */
@Composable
fun ScheduleSection(runner: SchedulerRunner, services: AppServices, person: Person) {
    val scheduler = runner.scheduler
    val offUi = rememberOffUi(services)
    var version by remember { mutableStateOf(0) }
    var upcoming by remember { mutableStateOf(emptyList<Post>()) }
    var waiting by remember { mutableStateOf(emptyList<Post>()) }
    var testRun by remember { mutableStateOf<List<PlannedSlot>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val names = remember(version) { services.destinations.list().associate { it.id to it.title } }
    val products = remember(version) { services.products.products().associate { it.id to it.title } }
    val overrides = remember(version, person) { services.team.overrides() }
    val canSchedule = TeamPermissions.allows(person, Action.SCHEDULE, overrides)

    LaunchedEffect(version) {
        withContext(services.io) {
            val now = services.clock.instant()
            upcoming = scheduler.calendar(now.minus(Duration.ofHours(HOURS_BACK)), now.plus(Duration.ofDays(DAYS_SHOWN)))
            waiting = scheduler.waitingForPerson()
        }
    }

    fun act(work: () -> Outcome<*, ScheduleRefusal>) = offUi.run(work) { r ->
        message = when (r) {
            is Outcome.Ok -> Strings["schedule.done"]
            is Outcome.Err -> Strings["schedule.refusal.${r.error.name}"]
        }
        version++
    }

    fun drop(p: Post) = offUi.run({ scheduler.dropProduct(p.productId, person, overrides) }) { r ->
        message = when (r) {
            is Outcome.Ok -> Strings.format("schedule.dropped", r.value)
            is Outcome.Err -> Strings["schedule.refusal.${r.error.name}"]
        }
        version++
    }

    ScrollingColumn(spacing = 16.dp) {
        PageHeader(Strings["tabs.schedule"], Strings["schedule.help"]) {
            OutlinedButton(onClick = { offUi.run({ scheduler.planSlots() }) { testRun = it } }) {
                Icon(Icons.Outlined.Science, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(Strings["schedule.testRun"])
            }
            OutlinedButton(onClick = { version++ }) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(Strings["schedule.refresh"])
            }
        }
        message?.let { Banner(it, tone = Tone.INFO) }

        testRun?.let { slots ->
            SectionCard(Strings.format("schedule.testRun.title", slots.size), Strings["schedule.testRun.subtitle"], trailing = {
                TextButton(onClick = { testRun = null }) { Text(Strings["schedule.testRun.close"]) }
            }) {
                if (slots.isEmpty()) Text(Strings["schedule.testRun.none"], style = MaterialTheme.typography.bodyMedium)
                slots.take(MAX_ROWS).forEach { s ->
                    ListRow(
                        "${time(s.slot)}  ${names[s.destinationId].orEmpty()}",
                        products[s.productId].orEmpty(),
                        leading = Icons.Outlined.Schedule,
                    )
                }
            }
        }

        if (waiting.isNotEmpty()) {
            SectionCard(Strings["schedule.waiting"], Strings["schedule.waiting.subtitle"]) {
                waiting.forEach { p ->
                    PostRow(p, names, products) {
                        if (canSchedule) {
                            TextButton(onClick = {
                                act { scheduler.replanNext(p.id, person, overrides) }
                            }) { Text(Strings["schedule.replan"]) }
                            TextButton(onClick = { act { scheduler.cancel(p.id, person, overrides) } }) { Text(Strings["schedule.cancel"]) }
                        }
                    }
                }
            }
        }

        if (upcoming.isEmpty()) {
            EmptyState(Icons.Outlined.CalendarMonth, Strings["schedule.empty"], Strings["schedule.empty.body"])
        }
        upcoming.groupBy { it.slot.atZone(ZoneId.systemDefault()).toLocalDate() }.forEach { (day, list) ->
            SectionCard(DAY.format(day), Strings.format("schedule.day.count", list.size)) {
                list.forEach { p ->
                    PostRow(p, names, products) {
                        if (canSchedule && p.state in OPEN) {
                            PostMenu(
                                onPush = { act { scheduler.push(p.id, person, overrides) } },
                                onSkip = { act { scheduler.skip(p.id, person, overrides) } },
                                onHold = { act { scheduler.hold(p.id, person, overrides) } },
                                onDrop = { drop(p) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PostRow(p: Post, names: Map<Long, String>, products: Map<Long, String>, actions: @Composable () -> Unit) {
    val reason = p.reason?.let { runCatching { Strings["hold.$it"] }.getOrDefault(it) }
    ListRow(
        title = "${time(p.slot)}  ${names[p.destinationId].orEmpty()}",
        subtitle = listOfNotNull(products[p.productId], reason).joinToString(" · "),
        leading = Icons.Outlined.Schedule,
    ) {
        if (p.dryRun) StatusBadge(Strings["mode.dryRun"])
        StatusBadge(Strings["postState.${p.state.name}"], toneOf(p.state))
        actions()
    }
}

@Composable
private fun PostMenu(onPush: () -> Unit, onSkip: () -> Unit, onHold: () -> Unit, onDrop: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Outlined.MoreHoriz, contentDescription = Strings["schedule.actions"]) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                Strings["schedule.push"] to onPush,
                Strings["schedule.skip"] to onSkip,
                Strings["schedule.hold"] to onHold,
                Strings["schedule.drop"] to onDrop,
            ).forEach { (label, action) ->
                DropdownMenuItem(text = { Text(label) }, onClick = {
                    open = false
                    action()
                })
            }
        }
    }
}

private fun toneOf(state: PostState): Tone = when (state) {
    PostState.SENT, PostState.CLOSED -> Tone.SUCCESS
    PostState.PLANNED, PostState.QUEUED, PostState.FILLED, PostState.SENDING -> Tone.INFO
    PostState.HELD, PostState.MISSED, PostState.UNKNOWN -> Tone.WARNING
    PostState.FAILED -> Tone.DANGER
    PostState.SKIPPED, PostState.EXPIRED, PostState.CANCELLED -> Tone.NEUTRAL
}

// Display only: times in the PC's own zone. Logic stays in UTC and each destination's zone.
private fun time(instant: Instant): String = TIME.format(instant.atZone(ZoneId.systemDefault()))

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE HH:mm")
private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE d MMMM")
private val OPEN = setOf(PostState.PLANNED, PostState.QUEUED)
private const val DAYS_SHOWN = 3L
private const val HOURS_BACK = 12L
private const val MAX_ROWS = 200
