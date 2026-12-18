package autopost.core.data

import autopost.core.domain.CheckCounters
import autopost.core.domain.Money
import autopost.core.domain.ProductState
import autopost.core.domain.ProductType
import autopost.core.domain.SourceKind
import java.time.Instant
import autopost.core.data.db.Product as ProductRow
import autopost.core.data.db.Product_history as HistoryDbRow
import autopost.core.data.db.Product_source as SourceRow

internal fun Boolean.toLong(): Long = if (this) 1 else 0

internal fun SourceRow.toSource() = CatalogSource(
    id,
    SourceKind.valueOf(kind),
    location,
    host,
    ProductType.valueOf(product_type),
    profile,
    account_id,
    enabled == 1L,
    etag,
    last_modified,
    last_run_ms?.let(Instant::ofEpochMilli),
    good_loads,
    suspect_count.toInt(),
    suspect_signature,
)

internal fun ProductRow.toProduct() = CatalogProduct(
    id,
    source_id,
    external_id,
    title,
    description,
    image_url,
    link,
    ProductType.valueOf(product_type),
    ProductState.valueOf(state),
    Money.orNull(price_minor, currency),
    in_stock == 1L,
    content_hash,
    offer_hash,
    CheckCounters(restock_streak.toInt(), failed_loads.toInt(), not_found_loads.toInt()),
    Money.orNull(pending_price_minor, pending_currency),
    Instant.ofEpochMilli(created_at_ms),
    last_checked_ms?.let(Instant::ofEpochMilli),
    last_ok_ms?.let(Instant::ofEpochMilli),
    last_alert_ms?.let(Instant::ofEpochMilli),
    seen_in_load,
)

internal fun HistoryDbRow.toHistory() = HistoryRow(
    id,
    product_id,
    Instant.ofEpochMilli(at_ms),
    HistoryKind.valueOf(kind),
    Money.orNull(price_minor, currency),
    in_stock?.let { it == 1L },
    state?.let(ProductState::valueOf),
    content_hash,
    offer_hash,
    detail,
)
