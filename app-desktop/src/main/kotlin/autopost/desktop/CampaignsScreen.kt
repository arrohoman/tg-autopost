package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import autopost.core.data.Campaign
import autopost.core.data.CatalogProduct
import autopost.core.domain.Action
import autopost.core.domain.InquiryOutcome
import autopost.core.domain.Person
import autopost.core.domain.TeamPermissions
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneOffset

/** A campaign's results: live posts of its products between its dates. */
data class CampaignResults(
    val campaign: Campaign,
    val sent: Int,
    val views: Int,
    val reactions: Int,
    val deleted: Int,
    val inquiries: Int,
    val sold: Int,
)

object Campaigns {
    fun results(services: AppServices): List<CampaignResults> {
        val all = services.inbox.campaigns()
        if (all.isEmpty()) return emptyList()
        val since = all.minOf { it.startsOn }.atStartOfDay(ZoneOffset.UTC).toInstant()
        val posts = services.metrics.results(since)
        val counts = services.inbox.countsByPost(since)
        return all.map { c ->
            val inRange = posts.filter { p ->
                val day = LocalDate.ofInstant(p.sentAt, ZoneOffset.UTC)
                p.productId in c.productIds && !day.isBefore(c.startsOn) && !day.isAfter(c.endsOn)
            }
            CampaignResults(
                c,
                inRange.size,
                inRange.sumOf { it.views ?: 0 },
                inRange.sumOf { it.reactions },
                inRange.count { it.deletedAt != null },
                inRange.sumOf { counts[it.postId]?.inquiries ?: 0 },
                inRange.sumOf { counts[it.postId]?.sold ?: 0 },
            )
        }
    }
}

/**
 * Campaigns (PLAN.md Sprint 13): a name, dates and products; the page adds up what those products' live posts did in
 * that time. Creating one needs the right to manage products. It changes nothing about planning or sending.
 */
@Composable
fun CampaignsSection(services: AppServices, person: Person) {
    var version by remember { mutableStateOf(0) }
    var results by remember { mutableStateOf(emptyList<CampaignResults>()) }
    var products by remember { mutableStateOf(emptyList<CatalogProduct>()) }
    val mayEdit = remember(person) { TeamPermissions.allows(person, Action.MANAGE_PRODUCTS, services.team.overrides()) }
    LaunchedEffect(person, version) {
        withContext(services.io) {
            results = Campaigns.results(services)
            products = services.products.products()
        }
    }
    ScrollingColumn(spacing = 16.dp) {
        PageHeader(Strings["tabs.campaigns"], Strings["campaigns.subtitle"])
        if (mayEdit) NewCampaign(services, person, products) { version++ }
        if (results.isEmpty()) EmptyState(Icons.Outlined.Campaign, Strings["campaigns.empty"], Strings["campaigns.empty.body"])
        results.forEach { r ->
            SectionCard(
                r.campaign.name,
                "${r.campaign.startsOn} – ${r.campaign.endsOn} · " + Strings.format("campaigns.products", r.campaign.productIds.size),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    LabelValue(Strings["campaigns.sent"], r.sent.toString(), Modifier.width(110.dp))
                    LabelValue(Strings["dashboard.views"], r.views.toString(), Modifier.width(110.dp))
                    LabelValue(Strings["dashboard.reactions"], r.reactions.toString(), Modifier.width(110.dp))
                    LabelValue(Strings["dashboard.deleted"], r.deleted.toString(), Modifier.width(110.dp))
                    LabelValue(Strings["dashboard.inquiries"], r.inquiries.toString(), Modifier.width(110.dp))
                    LabelValue(Strings["inbox.outcome.${InquiryOutcome.SOLD.name}"], r.sold.toString(), Modifier.width(110.dp))
                }
            }
        }
    }
}

@Composable
private fun NewCampaign(services: AppServices, person: Person, products: List<CatalogProduct>, onSaved: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var start by remember { mutableStateOf(LocalDate.now(services.clock).toString()) }
    var end by remember { mutableStateOf(LocalDate.now(services.clock).plusDays(DEFAULT_DAYS).toString()) }
    var chosen by remember { mutableStateOf(emptySet<Long>()) }
    var problem by remember { mutableStateOf<String?>(null) }
    SectionCard(Strings["campaigns.new"], Strings["campaigns.new.help"]) {
        Field(Strings["campaigns.name"], name) { name = it }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(start, {
                start = it
            }, label = { Text(Strings["campaigns.start"]) }, singleLine = true, modifier = Modifier.width(200.dp))
            OutlinedTextField(end, {
                end = it
            }, label = { Text(Strings["campaigns.end"]) }, singleLine = true, modifier = Modifier.width(200.dp))
        }
        products.forEach { p -> Tick(p.title, p.id in chosen) { on -> chosen = if (on) chosen + p.id else chosen - p.id } }
        Button(enabled = name.isNotBlank() && chosen.isNotEmpty(), onClick = {
            val s = runCatching { LocalDate.parse(start.trim()) }.getOrNull()
            val e = runCatching { LocalDate.parse(end.trim()) }.getOrNull()
            if (s == null || e == null || e.isBefore(s)) {
                problem = Strings["campaigns.badDates"]
                return@Button
            }
            // Checked again on the press, not only by showing the form.
            if (!TeamPermissions.allows(person, Action.MANAGE_PRODUCTS, services.team.overrides())) return@Button
            services.inbox.addCampaign(name, s, e, chosen, person.id)
            name = ""
            chosen = emptySet()
            problem = null
            onSaved()
        }) { Text(Strings["campaigns.save"]) }
        problem?.let { Banner(it, tone = Tone.WARNING) }
    }
}

private const val DEFAULT_DAYS = 30L
