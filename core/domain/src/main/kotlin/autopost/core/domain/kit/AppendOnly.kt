package autopost.core.domain.kit

/**
 * A record that only grows: entries are added and read, never changed or removed. The audit log is one (guardrail 8),
 * product history and the decision record (Sprint 16) are others. Stores built on a database also refuse UPDATE and
 * DELETE with triggers, so not even a mistake in code can rewrite the past.
 *
 * [N] is what a caller adds, [E] is what is read back (with its id and time).
 */
interface AppendOnly<N, E> {
    fun add(entry: N): E

    /** The newest entries first. */
    fun recent(limit: Long = DEFAULT_RECENT): List<E>

    fun count(): Long

    companion object {
        const val DEFAULT_RECENT: Long = 100
    }
}

/** An in-memory [AppendOnly] for tests and fakes. It hands out copies of its list, so callers cannot change what is kept. */
class MemoryAppendOnly<N, E>(private val toEntry: (id: Long, entry: N) -> E) : AppendOnly<N, E> {
    private val entries = mutableListOf<E>()

    @Synchronized
    override fun add(entry: N): E = toEntry(entries.size + 1L, entry).also { entries += it }

    @Synchronized
    override fun recent(limit: Long): List<E> = entries.asReversed().take(limit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).toList()

    @Synchronized
    override fun count(): Long = entries.size.toLong()
}
