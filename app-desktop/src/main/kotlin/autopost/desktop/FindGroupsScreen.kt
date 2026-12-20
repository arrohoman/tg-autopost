package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import autopost.core.domain.CommunityKind
import autopost.core.domain.FoundGroup
import autopost.core.domain.JoinGate
import autopost.core.domain.JoinOutcome
import autopost.core.domain.Outcome
import autopost.core.domain.Person
import autopost.core.domain.SearchFilter
import autopost.core.domain.SearchSource
import autopost.telegram.BotPage
import autopost.telegram.SearchError
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Find groups (PLAN.md Sprint 12): search Telegram and the search bots ticked, one press at a time, then join one group
 * at a time with a chosen account. There is no "join all", nothing searches in the background, and a joined group waits
 * on the Groups page for a permission record before it can ever be posted to.
 */
@Composable
fun FindGroupsSection(services: AppServices, telegram: TelegramService, person: Person) {
    val service = remember(person) { GroupSearchService(services, telegram, { person }) }
    val scope = rememberCoroutineScope()
    var accounts by remember { mutableStateOf(emptyList<Long>()) }
    var account by remember { mutableStateOf<Long?>(null) }
    var filter by remember { mutableStateOf(SearchFilter()) }
    var results by remember { mutableStateOf(emptyList<FoundGroup>()) }
    var pages by remember { mutableStateOf(emptyList<BotPage>()) }
    var message by remember { mutableStateOf<Pair<String, Tone>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var version by remember { mutableStateOf(0) }

    LaunchedEffect(person, version) {
        withContext(services.io) {
            accounts = service.usableAccounts()
            if (account !in accounts) account = accounts.firstOrNull()
            if (results.isEmpty()) results = service.recent(filter).take(autopost.core.domain.FoundGroups.PAGE)
        }
    }

    fun show(problems: List<FindProblem>) {
        message = problems.firstOrNull()?.let { describe(it) to Tone.WARNING }
    }

    ScrollingColumn(spacing = 16.dp) {
        PageHeader(Strings["tabs.find"], Strings["find.subtitle"])
        Banner(Strings["find.rule.title"], Strings["find.rule.body"], Tone.INFO, Icons.Outlined.Info)
        if (accounts.isEmpty()) {
            EmptyState(Icons.Outlined.TravelExplore, Strings["find.noAccount"], Strings["find.noAccount.body"])
            return@ScrollingColumn
        }
        SectionCard(Strings["find.account"], account?.let { joinLine(service.joinGate(it)) }) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                accounts.forEach { id -> Choice(labelOf(telegram, id), account == id) { account = id } }
            }
        }
        SearchCard(filter, service.botSettings.all().filter { it.usable }.map { it.source }, busy, onChange = { filter = it }) {
            val chosen = account ?: return@SearchCard
            busy = true
            scope.launch {
                when (val r = service.search(chosen, filter)) {
                    is Outcome.Ok -> {
                        results = r.value.groups
                        pages = r.value.pages
                        show(r.value.problems)
                        if (r.value.problems.isEmpty() && r.value.groups.isEmpty()) message = Strings["find.none"] to Tone.NEUTRAL
                    }
                    is Outcome.Err -> show(listOf(r.error))
                }
                busy = false
            }
        }
        message?.let { (text, tone) -> Banner(text, tone = tone) }
        ResultsCard(service, results, account, busy) { group ->
            val chosen = account ?: return@ResultsCard
            busy = true
            scope.launch {
                message = when (val r = service.join(chosen, group)) {
                    is Outcome.Ok -> joinedText(r.value, group) to if (r.value == JoinOutcome.JOINED) Tone.SUCCESS else Tone.WARNING
                    is Outcome.Err -> describe(r.error) to Tone.WARNING
                }
                busy = false
                version++
            }
        }
        if (pages.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pages.filter { it.nextButton != null }.forEach { page ->
                    OutlinedButton(enabled = !busy, onClick = {
                        val chosen = account ?: return@OutlinedButton
                        busy = true
                        scope.launch {
                            when (val r = service.more(chosen, page, filter)) {
                                is Outcome.Ok -> {
                                    results = (results + r.value.groups).distinctBy { it.chatId }
                                    pages = pages - page + r.value.pages
                                    show(r.value.problems)
                                }
                                is Outcome.Err -> show(listOf(r.error))
                            }
                            busy = false
                        }
                    }) { Text(Strings.format("find.more", "@${page.bot.botUsername}")) }
                }
            }
        }
        SearchBotsCard(service, account, busy) { message = it }
    }
}

@Composable
private fun SearchCard(
    filter: SearchFilter,
    bots: List<SearchSource>,
    busy: Boolean,
    onChange: (SearchFilter) -> Unit,
    onSearch: () -> Unit,
) {
    SectionCard(Strings["find.search"], Strings["find.search.help"]) {
        Field(Strings["find.keywords"], filter.keywords) { onChange(filter.copy(keywords = it)) }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Tick(Strings["find.kind.groups"], CommunityKind.SUPERGROUP in filter.kinds) { on ->
                onChange(filter.copy(kinds = if (on) filter.kinds + CommunityKind.SUPERGROUP else filter.kinds - CommunityKind.SUPERGROUP))
            }
            Tick(Strings["find.kind.channels"], CommunityKind.CHANNEL in filter.kinds) { on ->
                onChange(filter.copy(kinds = if (on) filter.kinds + CommunityKind.CHANNEL else filter.kinds - CommunityKind.CHANNEL))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(modifier = Modifier.width(200.dp)) {
                SmallField(Strings["find.minMembers"], filter.minMembers?.toString().orEmpty()) {
                    onChange(filter.copy(minMembers = it.trim().toIntOrNull()))
                }
            }
            Column(modifier = Modifier.width(200.dp)) {
                SmallField(Strings["find.maxMembers"], filter.maxMembers?.toString().orEmpty()) {
                    onChange(filter.copy(maxMembers = it.trim().toIntOrNull()))
                }
            }
            Column(modifier = Modifier.width(260.dp)) {
                SmallField(Strings["find.languages"], filter.languages.joinToString(", ")) { text ->
                    onChange(filter.copy(languages = text.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()))
                }
            }
        }
        Text(Strings["find.sources"], style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            (listOf(SearchSource.TELEGRAM) + bots).forEach { s ->
                Tick(sourceLabel(s), s in filter.sources) { on ->
                    onChange(
                        filter.copy(
                            sources = if (on) {
                                filter.sources + s
                            } else {
                                filter.sources -
                                    s
                            },
                        ),
                    )
                }
            }
        }
        Button(enabled = !busy && filter.keywords.isNotBlank() && filter.sources.isNotEmpty(), onClick = onSearch) {
            Text(if (busy) Strings["find.searching"] else Strings["find.searchButton"])
        }
    }
}

@Composable
private fun SmallField(label: String, value: String, onChange: (String) -> Unit) {
    androidx.compose.material3.OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true)
}

@Composable
private fun ResultsCard(
    service: GroupSearchService,
    results: List<FoundGroup>,
    account: Long?,
    busy: Boolean,
    onJoin: (FoundGroup) -> Unit,
) {
    SectionCard(Strings["find.results"], Strings["find.results.help"]) {
        if (results.isEmpty()) {
            EmptyState(Icons.Outlined.Groups, Strings["find.results.empty"], Strings["find.results.empty.body"])
            return@SectionCard
        }
        val gateOpen = account?.let { service.joinGate(it) } == JoinGate.Allowed
        results.forEach { g ->
            val owner = service.ownerOf(g.chatId)
            val last = service.lastTry(g.chatId)
            ListRow(
                title = g.title.ifBlank { "@${g.username}" },
                subtitle = listOfNotNull(
                    g.username?.let { "@$it" },
                    Strings[if (g.kind == CommunityKind.CHANNEL) "find.kind.channel" else "find.kind.group"],
                    g.members?.let { Strings.format("find.members", it) },
                    g.description.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() },
                ).joinToString(" · "),
                leading = Icons.Outlined.Groups,
            ) {
                g.sources.forEach { StatusBadge(sourceLabel(it), Tone.NEUTRAL) }
                if (g.joinByRequest) StatusBadge(Strings["find.byRequest"], Tone.INFO)
                when {
                    owner != null -> StatusBadge(Strings["find.kept"], Tone.SUCCESS)
                    last?.outcome == JoinOutcome.REQUESTED -> StatusBadge(Strings["find.requested"], Tone.INFO)
                    else -> TextButton(enabled = !busy && gateOpen, onClick = { onJoin(g) }) { Text(Strings["find.join"]) }
                }
            }
        }
    }
}

/** Owner: switch each search bot on, with the date its terms were checked. Anyone allowed: start a bot once per account. */
@Composable
private fun SearchBotsCard(service: GroupSearchService, account: Long?, busy: Boolean, onMessage: (Pair<String, Tone>) -> Unit) {
    val scope = rememberCoroutineScope()
    var version by remember { mutableStateOf(0) }
    val bots = remember(version) { service.botSettings.all() }
    SectionCard(Strings["find.bots"], Strings["find.bots.help"]) {
        bots.forEach { bot ->
            var date by remember(bot) { mutableStateOf(bot.termsChecked?.toString().orEmpty()) }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("@${bot.source.botUsername}", modifier = Modifier.width(160.dp))
                StatusBadge(Strings[if (bot.usable) "find.bot.on" else "find.bot.off"], if (bot.usable) Tone.SUCCESS else Tone.NEUTRAL)
                if (service.botSettings.mayEdit()) {
                    Column(modifier = Modifier.width(200.dp)) { SmallField(Strings["find.bot.terms"], date) { date = it } }
                    TextButton(onClick = {
                        val parsed = runCatching { LocalDate.parse(date.trim()) }.getOrNull()
                        val saved = service.botSettings.save(bot.copy(on = !bot.on, termsChecked = parsed ?: bot.termsChecked))
                        if (!saved) onMessage(Strings["find.bot.needsDate"] to Tone.WARNING)
                        version++
                    }) { Text(Strings[if (bot.on) "find.bot.turnOff" else "find.bot.turnOn"]) }
                }
                if (bot.usable && account != null) {
                    TextButton(enabled = !busy, onClick = {
                        scope.launch {
                            onMessage(
                                when (val r = service.startBot(account, bot.source)) {
                                    is Outcome.Ok -> Strings.format("find.bot.started", "@${bot.source.botUsername}") to Tone.SUCCESS
                                    is Outcome.Err -> describe(r.error) to Tone.WARNING
                                },
                            )
                        }
                    }) { Text(Strings["find.bot.start"]) }
                }
            }
        }
    }
}

private fun labelOf(telegram: TelegramService, accountId: Long): String =
    telegram.cards.value.firstOrNull { it.account.id == accountId }?.account?.label ?: "Account $accountId"

private fun sourceLabel(source: SearchSource): String = when (source) {
    SearchSource.TELEGRAM -> Strings["find.source.telegram"]
    SearchSource.DIRECT -> Strings["find.source.direct"]
    else -> "@${source.botUsername}"
}

private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun local(at: java.time.Instant): String = TIME.format(at.atZone(ZoneId.systemDefault()))

private fun joinLine(gate: JoinGate): String = when (gate) {
    JoinGate.Allowed -> Strings["find.gate.ok"]
    is JoinGate.DailyLimit -> Strings.format("find.gate.daily", local(gate.nextAt))
    is JoinGate.TooSoon -> Strings.format("find.gate.soon", local(gate.nextAt))
    is JoinGate.Stopped -> Strings.format("find.gate.stopped", local(gate.until))
}

private fun joinedText(outcome: JoinOutcome, group: FoundGroup): String = when (outcome) {
    JoinOutcome.JOINED -> Strings.format("find.joined", group.title)
    JoinOutcome.REQUESTED -> Strings.format("find.joinRequested", group.title)
    JoinOutcome.FLOOD_WAIT -> Strings["find.joinFlood"]
    JoinOutcome.TOO_MANY_CHANNELS -> Strings["find.tooMany"]
    JoinOutcome.FAILED -> Strings.format("find.joinFailed", group.title)
}

internal fun describe(problem: FindProblem): String = when (problem) {
    FindProblem.NotAllowed -> Strings["find.problem.notAllowed"]
    FindProblem.NotSignedIn -> Strings["find.problem.notSignedIn"]
    FindProblem.AccountPaused -> Strings["find.problem.paused"]
    FindProblem.BotOff -> Strings["find.problem.botOff"]
    FindProblem.DryRunBuild -> Strings["find.problem.dryRunBuild"]
    is FindProblem.Waiting -> Strings.format("find.problem.waiting", local(problem.until))
    is FindProblem.OtherAccount -> Strings["find.problem.otherAccount"]
    is FindProblem.Limit -> joinLine(problem.gate)
    is FindProblem.Search -> describe(problem.error)
}

private fun describe(error: SearchError): String = when (error) {
    is SearchError.FloodWait -> Strings.format("find.problem.flood", error.seconds)
    SearchError.NoReply -> Strings["find.problem.noReply"]
    SearchError.NotFound -> Strings["find.problem.notFound"]
    SearchError.NotAPerson -> Strings["find.problem.notAPerson"]
    SearchError.NotSignedIn -> Strings["find.problem.notSignedIn"]
    is SearchError.Telegram -> Strings.format("find.problem.telegram", error.message)
}
