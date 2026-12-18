package autopost.core.data

import autopost.core.data.db.AutopostDatabase

/** The channel posts we have read: what each said (as a hash), which product it made, and whether it was deleted. */
class ChannelPosts(private val db: AutopostDatabase, private val products: ProductRepository) {
    private val q get() = db.productQueries

    fun tracked(sourceId: Long, messageId: Long): TrackedMessage? = DbLock.run {
        q.messageById(sourceId, messageId).executeAsOneOrNull()?.let {
            TrackedMessage(
                it.message_id,
                it.product_id,
                it.text_hash,
                it.deleted == 1L,
            )
        }
    }

    fun live(sourceId: Long): List<TrackedMessage> = DbLock.run {
        q.liveMessages(sourceId).executeAsList().map { TrackedMessage(it.message_id, it.product_id, it.text_hash, false) }
    }

    /** The newest message id read from this channel so far, or 0. */
    fun lastMessageId(sourceId: Long): Long = DbLock.run { q.lastMessageId(sourceId).executeAsOne().MAX ?: 0L }

    fun remember(sourceId: Long, messageId: Long, productId: Long?, textHash: String): Unit = DbLock.run {
        db.transaction {
            if (q.messageById(sourceId, messageId).executeAsOneOrNull() == null) {
                q.insertMessage(sourceId, messageId, productId, textHash)
            } else {
                q.setMessageHash(textHash, productId, sourceId, messageId)
            }
        }
    }

    /** The owner deleted a channel post: its product is archived (a person did that), and the history says why. */
    fun deleted(sourceId: Long, messageId: Long): Unit = DbLock.run {
        db.transaction {
            val message = q.messageById(sourceId, messageId).executeAsOneOrNull() ?: return@transaction
            if (message.deleted == 1L) return@transaction
            q.markMessageDeleted(sourceId, messageId)
            message.product_id?.let {
                products.archive(it, "system", HistoryKind.CHANNEL_POST_DELETED, "channel post $messageId was deleted")
            }
        }
    }
}
