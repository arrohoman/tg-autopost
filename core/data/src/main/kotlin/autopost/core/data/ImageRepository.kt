package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.ImageKeys
import java.time.Clock
import java.time.Duration
import java.time.Instant
import autopost.core.data.db.Image as ImageRow
import autopost.core.data.db.Template as TemplateRow

/** One version of a template: its layout (the JSON the renderer reads) and what it draws. Never edited once saved. */
data class TemplateVersion(
    val id: String,
    val version: Int,
    val layout: String,
    val layoutHash: String,
    val placeholders: Set<String>,
    val showsPrice: Boolean,
)

/** A drawn image on disk, named by its key. [kept] files belong to a sent post and are never cleaned up. */
data class ImageRecord(
    val key: String,
    val productId: Long,
    val templateId: String,
    val templateVersion: Int,
    val language: String,
    val dataHash: String,
    val fileName: String,
    val fileSha256: String,
    val lastUsedAt: Instant,
    val kept: Boolean,
)

/** What a new image row says. */
data class NewImage(
    val key: String,
    val productId: Long,
    val template: TemplateVersion,
    val language: String,
    val dataHash: String,
    val fileName: String,
    val fileSha256: String,
)

/**
 * Template versions and the images drawn from them (PLAN.md Sprint 6). A changed layout is a new version, so its images
 * are drawn again and Ready posts are rebuilt (Sprint 8); an unchanged one is the same version.
 */
class ImageRepository(private val db: AutopostDatabase, private val clock: Clock, private val audit: AuditLog) {
    private val q get() = db.imageQueries

    /**
     * Saves [layout] as the template's next version, or returns the latest one if it is the same layout. [draws] are the
     * values its boxes show (read from the layout by the caller), so what the template draws is kept with the version.
     */
    fun saveTemplate(id: String, layout: String, draws: Set<String>, actor: String): TemplateVersion = DbLock.run {
        db.transactionWithResult {
            val hash = ImageKeys.sha256(listOf("layout-v1", layout))
            val latest = q.latestTemplate(id).executeAsOneOrNull()
            if (latest != null && latest.layout_hash == hash) return@transactionWithResult latest.toVersion()
            val version = (latest?.version ?: 0L) + 1
            val showsPrice = "price" in draws
            q.insertTemplate(
                id,
                version,
                layout,
                hash,
                draws.sorted().joinToString(","),
                if (showsPrice) 1 else 0,
                clock.instant().toEpochMilli(),
            )
            audit.append(actor, "template.saved", "template:$id", "version $version")
            q.templateVersion(id, version).executeAsOne().toVersion()
        }
    }

    fun latestTemplate(id: String): TemplateVersion? = DbLock.run { q.latestTemplate(id).executeAsOneOrNull()?.toVersion() }

    fun image(key: String): ImageRecord? = DbLock.run { q.imageByKey(key).executeAsOneOrNull()?.toRecord() }

    fun recordImage(new: NewImage): ImageRecord = DbLock.run {
        db.transactionWithResult {
            val now = clock.instant().toEpochMilli()
            q.insertImage(
                new.key, new.productId, new.template.id, new.template.version.toLong(), new.language, new.dataHash, new.fileName,
                new.fileSha256, now, now,
            )
            q.imageByKey(new.key).executeAsOne().toRecord()
        }
    }

    fun touch(key: String): Unit = DbLock.run { q.touchImage(clock.instant().toEpochMilli(), key) }

    /** The image went out with a sent post: its file is kept for good (Sprint 10 calls this). */
    fun keep(key: String): Unit = DbLock.run { q.keepImage(key) }

    /** Images not used by a sent post and not used for [unusedFor] (30 days by default). */
    fun stale(unusedFor: Duration = UNUSED_FOR): List<ImageRecord> = DbLock.run {
        q.staleImages(clock.instant().minus(unusedFor).toEpochMilli()).executeAsList().map { it.toRecord() }
    }

    /** Forgets an image row once its file is gone. A kept image is never forgotten. */
    fun forget(key: String): Unit = DbLock.run { q.forgetImage(key) }

    private fun TemplateRow.toVersion() = TemplateVersion(
        template_id,
        version.toInt(),
        layout,
        layout_hash,
        draws.split(",").filter { it.isNotEmpty() }.toSet(),
        shows_price == 1L,
    )

    private fun ImageRow.toRecord() = ImageRecord(
        image_key, product_id, template_id, template_version.toInt(), language, data_hash, file_name, file_sha256,
        Instant.ofEpochMilli(last_used_ms), kept == 1L,
    )

    companion object {
        val UNUSED_FOR: Duration = Duration.ofDays(30)
    }
}
