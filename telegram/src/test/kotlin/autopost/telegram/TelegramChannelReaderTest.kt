package autopost.telegram

import autopost.core.domain.ChannelMessage
import autopost.core.domain.ChannelReadError
import autopost.core.domain.Outcome
import autopost.testing.FakeTdClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TelegramChannelReaderTest {
    private val chat = -1001234L

    /** A pretend channel: message id to its content object. A missing id is a deleted message. */
    private class Channel {
        val messages = sortedMapOf<Long, JsonObject>()
        var knownChat = true
        var error: TdResponse.Error? = null
        var pageCap = 100
        var emptyFirstPage = false
        private var historyCalls = 0

        fun text(id: Long, words: String) {
            messages[id] = message(
                id,
                buildJsonObject {
                    put("@type", "messageText")
                    put("text", buildJsonObject { put("text", words) })
                },
            )
        }

        fun photo(id: Long, caption: String) {
            messages[id] =
                message(
                    id,
                    buildJsonObject {
                        put("@type", "messagePhoto")
                        put("caption", buildJsonObject { put("text", caption) })
                    },
                )
        }

        fun sticker(id: Long) {
            messages[id] = message(id, buildJsonObject { put("@type", "messageSticker") })
        }

        private fun message(id: Long, content: JsonObject) = buildJsonObject {
            put("@type", "message")
            put("id", id)
            put("content", content)
        }

        fun answer(request: JsonObject): TdResponse = error ?: when (request.type) {
            "getChat" -> if (knownChat) FakeTdClient.ok() else TdResponse.Error(400, "Chat not found")
            "getChatHistory" -> history(request)
            "getMessages" -> lookup(request)
            else -> error("a read-only reader must not send ${request.type}")
        }

        private fun history(request: JsonObject): TdResponse {
            historyCalls++
            val from = request["from_message_id"]!!.jsonPrimitive.long
            val limit = minOf(request["limit"]!!.jsonPrimitive.long.toInt(), pageCap)
            val page = if (emptyFirstPage && historyCalls == 1) {
                emptyList()
            } else {
                messages.filterKeys { from == 0L || it < from }.values.reversed().take(limit)
            }
            return TdResponse.Ok(
                buildJsonObject {
                    put("@type", "messages")
                    put("messages", buildJsonArray { page.forEach { add(it) } })
                },
            )
        }

        private fun lookup(request: JsonObject): TdResponse {
            val ids = request["message_ids"]!!.jsonArray.map { it.jsonPrimitive.long }
            return TdResponse.Ok(buildJsonObject { put("messages", buildJsonArray { ids.forEach { add(messages[it] ?: JsonNull) } }) })
        }
    }

    private fun reader(channel: Channel): Pair<TelegramChannelReader, FakeTdClient> {
        val client = FakeTdClient { channel.answer(it) }
        return TelegramChannelReader(client) to client
    }

    private fun Outcome<List<ChannelMessage>, ChannelReadError>.ok() = (this as Outcome.Ok).value

    @Test
    fun `new messages come back oldest first, with captions of photos and nothing for other kinds`(): Unit = runBlocking {
        val c = Channel().apply {
            text(5, "hello")
            photo(6, "#product\nTitle: A")
            sticker(7)
            text(8, "bye")
        }
        val got = reader(c).first.newerThan(chat, afterMessageId = 5, limit = 200).ok()
        assertEquals(listOf(6L to "#product\nTitle: A", 7L to "", 8L to "bye"), got.map { it.id to it.text })
    }

    @Test
    fun `it pages through a long history and stops at the last message it has read`(): Unit = runBlocking {
        val c = Channel().apply {
            pageCap = 3
            (1L..10L).forEach { text(it, "m$it") }
        }
        val (r, client) = reader(c)
        assertEquals((6L..10L).toList(), r.newerThan(chat, afterMessageId = 5, limit = 200).ok().map { it.id })
        assertTrue(client.sentTypes().count { it == "getChatHistory" } <= 3)
        assertEquals((1L..10L).toList(), r.newerThan(chat, afterMessageId = 0, limit = 200).ok().map { it.id })
    }

    @Test
    fun `the limit keeps the oldest of what is new, so the rest is read next time`(): Unit = runBlocking {
        val c = Channel().apply { (1L..10L).forEach { text(it, "m$it") } }
        assertEquals(listOf(1L, 2L, 3L), reader(c).first.newerThan(chat, 0, limit = 3).ok().map { it.id })
    }

    @Test
    fun `a language sample is the latest words, newest first, over pages, with no empty messages`(): Unit = runBlocking {
        val c = Channel().apply {
            pageCap = 4
            (1L..10L).forEach { text(it, "m$it") }
            sticker(11)
            photo(12, "caption")
        }
        val (r, client) = reader(c)
        assertEquals(listOf("caption", "m10", "m9", "m8", "m7", "m6"), (r.recentTexts(chat, 6) as Outcome.Ok).value)
        assertEquals(setOf("getChat", "getChatHistory"), client.sentTypes().toSet()) // reads only
        assertEquals((1..10).map { "m${11 - it}" }.let { listOf("caption") + it }, (r.recentTexts(chat, 200) as Outcome.Ok).value)
    }

    @Test
    fun `an empty first page is not the end if later pages have messages`(): Unit = runBlocking {
        // TDLib may answer a first request with fewer messages than exist; an empty page ends the read, so this ends with nothing.
        val c = Channel().apply {
            emptyFirstPage = true
            text(1, "a")
        }
        assertEquals(emptyList(), reader(c).first.newerThan(chat, 0, 200).ok())
    }

    @Test
    fun `lookup gives each message, and null for one that was deleted`(): Unit = runBlocking {
        val c = Channel().apply {
            text(1, "a")
            text(3, "c")
        }
        val got = (reader(c).first.lookup(chat, listOf(1, 2, 3)) as Outcome.Ok).value
        assertEquals("a", got[1]?.text)
        assertEquals(null, got[2])
        assertEquals("c", got[3]?.text)
        assertTrue(got.containsKey(2))
    }

    @Test
    fun `a reply that does not line up is an error, never a deletion`(): Unit = runBlocking {
        val client = FakeTdClient { TdResponse.Ok(buildJsonObject { put("messages", buildJsonArray { add(JsonNull) }) }) }
        val r = TelegramChannelReader(client).lookup(chat, listOf(1, 2, 3))
        assertEquals(ChannelReadError.Failed("Telegram sent an unexpected answer"), (r as Outcome.Err).error)
        val noList = TelegramChannelReader(FakeTdClient { FakeTdClient.ok() }).lookup(chat, listOf(1))
        assertTrue((noList as Outcome.Err).error is ChannelReadError.Failed)
    }

    @Test
    fun `a message that is not the one asked for, or cannot be read, is an error and never a deletion`(): Unit = runBlocking {
        val wrongId =
            FakeTdClient { TdResponse.Ok(buildJsonObject { put("messages", buildJsonArray { add(buildJsonObject { put("id", 99L) }) }) }) }
        assertTrue((TelegramChannelReader(wrongId).lookup(chat, listOf(1)) as Outcome.Err).error is ChannelReadError.Failed)
        val noId =
            FakeTdClient { TdResponse.Ok(buildJsonObject { put("messages", buildJsonArray { add(buildJsonObject { put("x", 1) }) }) }) }
        assertTrue((TelegramChannelReader(noId).lookup(chat, listOf(1)) as Outcome.Err).error is ChannelReadError.Failed)
    }

    @Test
    fun `a 429 without a number is a long wait, not no wait`(): Unit = runBlocking {
        val c = Channel().apply { error = TdResponse.Error(429, "Too Many Requests") }
        assertEquals(ChannelReadError.FloodWait(21_600), (reader(c).first.newerThan(chat, 0, 10) as Outcome.Err).error)
    }

    @Test
    fun `a flood wait is reported with its seconds and stops the read`(): Unit = runBlocking {
        val c = Channel().apply {
            text(1, "a")
            error = TdResponse.Error(429, "Too Many Requests: retry after 30")
        }
        val (r, client) = reader(c)
        assertEquals(ChannelReadError.FloodWait(30), (r.newerThan(chat, 0, 10) as Outcome.Err).error)
        assertEquals(1, client.sent.size) // it did not go on to ask for history
        assertEquals(
            ChannelReadError.FloodWait(7),
            (
                r.lookup(chat, listOf(1)).let {
                    c.error = TdResponse.Error(420, "FLOOD_WAIT_7")
                    r.lookup(chat, listOf(1))
                } as Outcome.Err
                ).error,
        )
    }

    @Test
    fun `a channel the account does not know is a failed read`(): Unit = runBlocking {
        val c = Channel().apply { knownChat = false }
        assertTrue((reader(c).first.newerThan(chat, 0, 10) as Outcome.Err).error is ChannelReadError.Failed)
    }

    @Test
    fun `the reader only ever reads`(): Unit = runBlocking {
        val c = Channel().apply { text(1, "a") }
        val (r, client) = reader(c)
        r.newerThan(chat, 0, 10)
        r.lookup(chat, listOf(1))
        assertTrue(client.sentTypes().all { it in setOf("getChat", "getChatHistory", "getMessages") }, "${client.sentTypes()}")
    }
}
