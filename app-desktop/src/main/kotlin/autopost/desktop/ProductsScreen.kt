package autopost.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.ShoppingBag
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import autopost.core.data.CatalogProduct
import autopost.core.domain.Person
import autopost.core.domain.PriceText
import autopost.core.domain.ProductState
import kotlinx.coroutines.withContext

/**
 * The product catalog as the app sees it (read-only): what each product is, its price in US dollars, its state from the
 * last checks, and whether its posting is paused. Products come from the owner's channel and listed sites (Sprint 5).
 */
@Composable
fun ProductsSection(services: AppServices, person: Person) {
    var products by remember { mutableStateOf(emptyList<CatalogProduct>()) }
    var paused by remember { mutableStateOf(emptySet<Long>()) }
    LaunchedEffect(person) {
        withContext(services.io) {
            products = services.products.products().sortedWith(compareBy({ it.state.ordinal }, { it.title.lowercase() }))
            paused = services.products.pausedProducts().map { it.id }.toSet()
        }
    }
    ScrollingColumn(spacing = 16.dp) {
        PageHeader(
            Strings["tabs.products"],
            Strings.format(
                "products.subtitle",
                products.size,
                products.count {
                    it.state ==
                        ProductState.ACTIVE
                },
            ),
        )
        if (products.isEmpty()) {
            EmptyState(Icons.Outlined.Inventory2, Strings["products.empty"], Strings["products.empty.body"])
        } else {
            SectionCard {
                products.forEach { p ->
                    ListRow(
                        title = p.title,
                        subtitle = listOf(
                            Strings["productType.${p.productType.name}"],
                            p.price?.let { PriceText.show(it) } ?: Strings["products.noPrice"],
                        ).joinToString(" · "),
                        leading = Icons.Outlined.ShoppingBag,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (p.priceHeld) StatusBadge(Strings["products.priceHeld"], Tone.WARNING)
                            if (p.id in paused) StatusBadge(Strings["products.paused"], Tone.WARNING)
                            StatusBadge(Strings["productState.${p.state.name}"], toneOf(p.state))
                        }
                    }
                }
            }
            Text(Strings["products.help"], style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        }
    }
}

private fun toneOf(state: ProductState): Tone = when (state) {
    ProductState.ACTIVE -> Tone.SUCCESS
    ProductState.SOLD_OUT, ProductState.UNKNOWN -> Tone.WARNING
    ProductState.DELISTED -> Tone.DANGER
    ProductState.ARCHIVED -> Tone.NEUTRAL
}
