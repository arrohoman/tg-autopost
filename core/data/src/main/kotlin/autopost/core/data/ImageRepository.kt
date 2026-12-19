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

    fun template(id: String, version: Int): TemplateVersion? = DbLock.run {
        q.templateVersion(id, version.toLong()).executeAsOneOrNull()?.toVersion()
    }

    /** The newest image already drawn for this product, template version and language, if any (the preview panel). */
    fun drawnImage(productId: Long, templateId: String, templateVersion: Int, language: String): ImageRecord? = DbLock.run {
        q.newestImageFor(productId, templateId, templateVersion.toLong(), language).executeAsOneOrNull()?.toRecord()
    }

    fun image(key: String): ImageRecord? = DbLock.run { q.imageByKey(key).executeAsOneOrNull()?.toRecord() }

    /**
     * Hands out an image for use if its file is there ([usable]), marking it used, all under the same lock as [removeStale]:
     * a file is never deleted between being found and being handed out.
     */
    fun claim(key: String, usable: (ImageRecord) -> Boolean): ImageRecord? = DbLock.run {
        db.transactionWithResult {
            val record = q.imageByKey(key).executeAsOneOrNull()?.toRecord()
            if (record == null || !usable(record)) return@transactionWithResult null
            q.touchImage(clock.instant().toEpochMilli(), key)
            record
        }
    }

    /** Records a drawn image, or refreshes the row of one drawn again (its "kept" mark stays as it was). */
    fun recordImage(new: NewImage): ImageRecord = DbLock.run {
        db.transactionWithResult {
            val now = clock.instant().toEpochMilli()
            q.upsertImage(
                new.key, new.productId, new.template.id, new.template.version.toLong(), new.language, new.dataHash, new.fileName,
                new.fileSha256, now, now,
            )
            q.imageByKey(new.key).executeAsOne().toRecord()
        }
    }

    /** The image went out with a sent post: its file is kept for good (Sprint 10 calls this). False if there is no such image. */
    fun keep(key: String): Boolean = DbLock.run {
        db.transactionWithResult {
            q.keepImage(key)
            q.changes().executeAsOne() == 1L
        }
    }

    /** Images not used by a sent post and not used for [unusedFor] (30 days by default). */
    fun stale(unusedFor: Duration = UNUSED_FOR): List<ImageRecord> = DbLock.run {
        q.staleImages(clock.instant().minus(unusedFor).toEpochMilli()).executeAsList().map { it.toRecord() }
    }

    /**
     * Removes images not used by a sent post for [unusedFor]: each row is removed only if it is still stale at that
     * moment, and its file ([deleteFile]) only then, under the lock [claim] takes. Returns how many went.
     */
    fun removeStale(unusedFor: Duration = UNUSED_FOR, deleteFile: (ImageRecord) -> Unit): Int = DbLock.run {
        val cutoff = clock.instant().minus(unusedFor).toEpochMilli()
        stale(unusedFor).count { record ->
            db.transactionWithResult {
                q.forgetIfStale(record.key, cutoff)
                val removed = q.changes().executeAsOne() == 1L
                if (removed) deleteFile(record)
                removed
            }
        }
    }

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
