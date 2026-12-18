package autopost.core.domain.kit

import kotlin.test.Test
import kotlin.test.assertEquals

class AppendOnlyTest {
    private data class Entry(val id: Long, val text: String)

    @Test
    fun `entries get ids in order and are read newest first`() {
        val log = MemoryAppendOnly<String, Entry> { id, text -> Entry(id, text) }
        assertEquals(Entry(1, "a"), log.add("a"))
        log.add("b")
        log.add("c")
        assertEquals(listOf("c", "b"), log.recent(2).map { it.text })
        assertEquals(3, log.count())
    }

    @Test
    fun `what is read back is a copy, so a caller cannot change what was kept`() {
        val log = MemoryAppendOnly<String, Entry> { id, text -> Entry(id, text) }
        log.add("a")
        val read = log.recent()
        runCatching { (read as? MutableList<Entry>)?.clear() }
        assertEquals(listOf("a"), log.recent().map { it.text })
    }
}
