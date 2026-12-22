package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import autopost.core.data.AccountCard
import autopost.core.domain.Action
import autopost.core.domain.PermissionState
import autopost.core.domain.Person
import autopost.core.domain.PostState
import autopost.core.domain.PostTextState
import autopost.core.domain.TeamPermissions
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** One group's line on the dashboard. */
data class GroupLine(val title: String, val sent: Int, val views: Int, val deleted: Int, val flagged: Boolean, val memberChange: Int?)

/** Everything the dashboard shows, read once (PLAN.md Sprint 13). */
data class DashboardData(
    val liveToday: Int,
    val dryRunToday: Int,
    val waiting: Int,
    val openInquiries: Int,
    val views7: Int,
    val reactions7: Int,
    val replies7: Int,
    val deleted7: Int,
    val inquiries7: Int,
    val sold7: Int,
    val warnings: List<String>,
    val accounts: List<AccountCard>,
    val groups: List<GroupLine>,
)

/** Reads the dashboard's numbers. Times are UTC days; the screen shows local times. */
object Dashboard {
    fun read(services: AppServices): DashboardData {
        val now = services.clock.instant()
        val today = LocalDate.ofInstant(now, ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant()
        val week = now.minus(WEEK)
        val sentToday = services.posts.between(today, now.plus(DAY))
            .filter { it.state == PostState.SENT || it.state == PostState.CLOSED }
            .filter { (it.sentAt ?: Instant.EPOCH) >= today }
        val results = services.metrics.results(week)
        val inbox = services.inbox.stats(week)
        val destinations = services.destinations.list().associateBy { it.id }
        val groups = services.metrics.groups().map { g ->
            val members = services.metrics.members(g.destinationId)
            GroupLine(
                destinations[g.destinationId]?.title ?: "#${g.destinationId}",
                g.sent,
                g.views,
                g.deleted,
                g.flagged,
                members.takeIf { it.size >= 2 }?.let { it.first().second - it.last().second },
            )
        }.sortedByDescending { it.views }
        return DashboardData(
            liveToday = sentToday.count { !it.dryRun },
            dryRunToday = sentToday.count { it.dryRun },
            waiting = services.posts.inStates(listOf(PostState.HELD, PostState.MISSED)).size,
            openInquiries = inbox.open,
            views7 = results.sumOf { it.views ?: 0 },
            reactions7 = results.sumOf { it.reactions },
            replies7 = results.sumOf { it.replies },
            deleted7 = results.count { it.deletedAt != null },
            inquiries7 = inbox.received,
            sold7 = inbox.sold,
            warnings = warnings(services, groups, now),
            accounts = services.health.cards(),
            groups = groups.take(TOP_GROUPS),
        )
    }

    private fun warnings(services: AppServices, groups: List<GroupLine>, now: Instant): List<String> = buildList {
        groups.filter { it.flagged }.forEach { add(Strings.format("dashboard.warn.deletions", it.title, it.deleted, it.sent)) }
        services.health.cards().forEach { c ->
            if (c.pause != null) add(Strings.format("dashboard.warn.paused", c.account.label))
            services.posts.accountWaitUntil(c.account.id)?.takeIf { it.isAfter(now) }
                ?.let { add(Strings.format("dashboard.warn.waiting", c.account.label, shownAt(it))) }
        }
        services.destinations.list().forEach { d ->
            val p = d.permission
            if (p is PermissionState.Valid && p.record.reviewAt.isBefore(now.plus(REVIEW_SOON))) {
                add(Strings.format("dashboard.warn.review", d.title, shownAt(p.record.reviewAt)))
            }
            if (!d.isMember) add(Strings.format("dashboard.warn.notMember", d.title))
        }
    }

    /** The send log as CSV: one line per send, dry run or live, with the exact words. */
    fun sendLogCsv(services: AppServices, since: Instant): String {
        val titles = services.destinations.list().associate { it.id to it.title }
        val labels = services.health.cards().associate { it.account.id to it.account.label }
        return buildString {
            appendLine("time,mode,post,group,account,words")
            services.posts.sendLogSince(since).forEach { l ->
                appendLine(
                    listOf(
                        l.at.toString(),
                        l.mode,
                        l.postId.toString(),
                        titles[l.destinationId].orEmpty(),
                        labels[l.accountId].orEmpty(),
                        l.text,
                    )
                        .joinToString(",") { csv(it) },
                )
            }
        }
    }

    /**
     * The words for a native speaker to read (Sprint 15): each product's current words in every language (approved, or a
     * draft waiting), with the English back-translation. Product names and words only: no group, buyer or account.
     */
    fun languageReviewCsv(services: AppServices): String = buildString {
        appendLine("language,product,state,words,english back-translation,reads naturally (yes/no),notes and better wording")
        for (product in services.products.products().sortedBy { it.title.lowercase() }) {
            services.texts.all(product.id)
                .filter { it.state == PostTextState.APPROVED || it.state == PostTextState.DRAFT }
                .groupBy { it.language }.values.map { versions -> versions.maxBy { it.version } }
                .sortedBy { it.language }
                .forEach { t ->
                    appendLine(
                        listOf(t.language, product.title, t.state.name.lowercase(), t.text, t.backTranslation, "", "").joinToString(",") {
                            csv(it)
                        },
                    )
                }
        }
    }

    internal fun csv(v: String): String {
        val safe = if (v.firstOrNull() in FORMULA_START) "'$v" else v
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }

    private val REVIEW_SOON: Duration = Duration.ofDays(14)
    private val WEEK: Duration = Duration.ofDays(7)
    private val DAY: Duration = Duration.ofDays(1)
    private const val TOP_GROUPS = 10
    private val FORMULA_START = setOf('=', '+', '-', '@', '\t', '\r')
}

internal fun shownAt(at: Instant): String = TIME.format(at.atZone(ZoneId.systemDefault()))

private val TIME = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** The first page: today, the last 7 days, warnings, accounts and groups (PLAN.md Sprint 13). */
@Composable
fun DashboardSection(services: AppServices, person: Person) {
    var data by remember { mutableStateOf<DashboardData?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val mayExport = remember(person) { TeamPermissions.allows(person, Action.EXPORT_AUDIT, services.team.overrides()) }
    LaunchedEffect(person) { data = withContext(services.io) { Dashboard.read(services) } }

    ScrollingColumn(spacing = 16.dp) {
        PageHeader(Strings["tabs.dashboard"], Strings["dashboard.subtitle"]) {
            if (mayExport) {
                OutlinedButton(onClick = {
                    // Checked again on the press (guardrail 8), not only by showing the button.
                    if (!TeamPermissions.allows(person, Action.EXPORT_AUDIT, services.team.overrides())) return@OutlinedButton
                    val file = chooseFile("autopost-send-log.csv") ?: return@OutlinedButton
                    scope.launch {
                        withContext(services.io) {
                            Files.writeString(file, Dashboard.sendLogCsv(services, Instant.EPOCH))
                            services.audit.append(person.id, "sendlog.exported", "send_log")
                        }
                        notice = Strings.format("dashboard.exported", file.fileName.toString())
                    }
                }) {
                    Icon(Icons.Outlined.Download, contentDescription = null)
                    Text(Strings["dashboard.export"])
                }
                OutlinedButton(onClick = {
                    if (!TeamPermissions.allows(person, Action.EXPORT_AUDIT, services.team.overrides())) return@OutlinedButton
                    val file = chooseFile("autopost-language-review.csv") ?: return@OutlinedButton
                    scope.launch {
                        withContext(services.io) {
                            Files.writeString(file, Dashboard.languageReviewCsv(services))
                            services.audit.append(person.id, "language_review.exported", "post_text")
                        }
                        notice = Strings.format("dashboard.exported", file.fileName.toString())
                    }
                }) { Text(Strings["dashboard.languageReview"]) }
            }
        }
        notice?.let { Banner(it, tone = Tone.SUCCESS) }
        val d = data ?: return@ScrollingColumn
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Stat(Strings["dashboard.liveToday"], d.liveToday.toString())
            Stat(Strings["dashboard.dryRunToday"], d.dryRunToday.toString())
            Stat(Strings["dashboard.waiting"], d.waiting.toString(), if (d.waiting > 0) Tone.WARNING else Tone.NEUTRAL)
            Stat(Strings["dashboard.openInquiries"], d.openInquiries.toString())
        }
        SectionCard(Strings["dashboard.week"], Strings["dashboard.week.help"]) {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                LabelValue(Strings["dashboard.views"], d.views7.toString(), Modifier.width(120.dp))
                LabelValue(Strings["dashboard.reactions"], d.reactions7.toString(), Modifier.width(120.dp))
                LabelValue(Strings["dashboard.replies"], d.replies7.toString(), Modifier.width(120.dp))
                LabelValue(Strings["dashboard.deleted"], d.deleted7.toString(), Modifier.width(120.dp))
                LabelValue(Strings["dashboard.inquiries"], d.inquiries7.toString(), Modifier.width(120.dp))
                LabelValue(Strings["dashboard.sold"], d.sold7.toString(), Modifier.width(120.dp))
            }
        }
        SectionCard(Strings["dashboard.warnings"]) {
            if (d.warnings.isEmpty()) Text(Strings["dashboard.noWarnings"])
            d.warnings.forEach { ListRow(it, leading = Icons.Outlined.WarningAmber) }
        }
        SectionCard(Strings["tabs.accounts"]) {
            d.accounts.forEach { c ->
                ListRow(c.account.label, Strings.format("accounts.card.health", c.health)) {
                    if (c.pause != null) StatusBadge(Strings["dashboard.paused"], Tone.DANGER)
                    StatusBadge(Strings.format("accounts.card.health", c.health), if (c.health >= HEALTHY) Tone.SUCCESS else Tone.WARNING)
                }
            }
        }
        SectionCard(Strings["dashboard.groups"], Strings["dashboard.groups.help"]) {
            if (d.groups.isEmpty()) Text(Strings["dashboard.noResults"])
            d.groups.forEach { g ->
                ListRow(
                    g.title,
                    Strings.format("dashboard.groupLine", g.sent, g.views, g.deleted) +
                        (g.memberChange?.let { " · " + Strings.format("dashboard.members", if (it >= 0) "+$it" else "$it") } ?: ""),
                    leading = Icons.Outlined.Groups,
                ) { if (g.flagged) StatusBadge(Strings["dashboard.flagged"], Tone.DANGER) }
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String, tone: Tone = Tone.NEUTRAL) {
    SectionCard(modifier = Modifier.width(220.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.headlineMedium)
            if (tone != Tone.NEUTRAL) StatusBadge(Strings["dashboard.needsYou"], tone)
        }
    }
}

internal fun chooseFile(name: String, extension: String = ".csv"): java.nio.file.Path? {
    val dialog = java.awt.FileDialog(null as java.awt.Frame?, name, java.awt.FileDialog.SAVE).apply { file = name }
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val file = dialog.file ?: return null
    return java.nio.file.Path.of(dir, if (file.endsWith(extension)) file else "$file$extension")
}

private const val HEALTHY = 80
