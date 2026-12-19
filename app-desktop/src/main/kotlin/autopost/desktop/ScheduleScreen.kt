package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Alignment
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

    Text(Strings["schedule.help"], style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { version++ }) { Text(Strings["schedule.refresh"]) }
        OutlinedButton(onClick = { offUi.run({ scheduler.planSlots() }) { testRun = it } }) { Text(Strings["schedule.testRun"]) }
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }

    testRun?.let { slots ->
        Text(Strings.format("schedule.testRun.title", slots.size), style = MaterialTheme.typography.titleSmall)
        if (slots.isEmpty()) Text(Strings["schedule.testRun.none"])
        slots.take(MAX_ROWS).forEach { s ->
            Text(
                "${time(s.slot)}  ${names[s.destinationId].orEmpty()}  ·  ${products[s.productId].orEmpty()}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    if (waiting.isNotEmpty()) {
        Text(Strings["schedule.waiting"], style = MaterialTheme.typography.titleSmall)
        waiting.forEach { p ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                PostLine(p, names, products)
                if (canSchedule) {
                    TextButton(onClick = { act { scheduler.replanNext(p.id, person, overrides) } }) { Text(Strings["schedule.replan"]) }
                    TextButton(onClick = { act { scheduler.cancel(p.id, person, overrides) } }) { Text(Strings["schedule.cancel"]) }
                }
            }
        }
    }

    Text(Strings["schedule.calendar"], style = MaterialTheme.typography.titleSmall)
    if (upcoming.isEmpty()) Text(Strings["schedule.empty"])
    upcoming.groupBy { it.slot.atZone(ZoneId.systemDefault()).toLocalDate() }.forEach { (day, list) ->
        Text(DAY.format(day), style = MaterialTheme.typography.labelLarge)
        list.forEach { p ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                PostLine(p, names, products)
                if (canSchedule && p.state in OPEN) {
                    TextButton(onClick = { act { scheduler.push(p.id, person, overrides) } }) { Text(Strings["schedule.push"]) }
                    TextButton(onClick = { act { scheduler.skip(p.id, person, overrides) } }) { Text(Strings["schedule.skip"]) }
                    TextButton(onClick = { act { scheduler.hold(p.id, person, overrides) } }) { Text(Strings["schedule.hold"]) }
                    TextButton(onClick = {
                        offUi.run({ scheduler.dropProduct(p.productId, person, overrides) }) { r ->
                            message = when (r) {
                                is Outcome.Ok -> Strings.format("schedule.dropped", r.value)
                                is Outcome.Err -> Strings["schedule.refusal.${r.error.name}"]
                            }
                            version++
                        }
                    }) { Text(Strings["schedule.drop"]) }
                }
            }
        }
    }
}

@Composable
private fun PostLine(p: Post, names: Map<Long, String>, products: Map<Long, String>) {
    Column(modifier = Modifier.width(520.dp)) {
        Text("${time(p.slot)}  ${names[p.destinationId].orEmpty()}  ·  ${products[p.productId].orEmpty()}")
        Text(
            Strings["postState.${p.state.name}"] + (if (p.dryRun) Strings["schedule.dryRun"] else "") +
                (p.reason?.let { " · " + (runCatching { Strings["hold.$it"] }.getOrDefault(it)) } ?: ""),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

// Display only: times in the PC's own zone. Logic stays in UTC and each destination's zone.
private fun time(instant: Instant): String = TIME.format(instant.atZone(ZoneId.systemDefault()))

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE HH:mm")
private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE d MMMM")
private val OPEN = setOf(PostState.PLANNED, PostState.QUEUED)
private const val DAYS_SHOWN = 3L
private const val HOURS_BACK = 12L
private const val MAX_ROWS = 200
