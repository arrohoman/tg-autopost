package autopost.telegram

import autopost.core.domain.ChatRead
import autopost.core.domain.MessageFacts
import autopost.core.domain.MetricRead
import autopost.core.logging.LogChannel
import autopost.core.logging.Logs
import autopost.core.secrets.Redactor
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretRegistry
import autopost.testing.FakeClock
import autopost.testing.FakeTdClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramResultsTest {
    @TempDir
    lateinit var dir: Path

    private fun obj(block: JsonObjectBuilder.() -> Unit) = buildJsonObject(block)

    private fun TestScope.session(answer: (JsonObject) -> TdResponse): Pair<TelegramSignIn, FakeTdClient> {
        val client = FakeTdClient(answer)
        val registry = SecretRegistry()
        val config = TdlibConfig(
            true,
            AccountFolder.forAccount(dir, 1),
            Secret.of("00".repeat(32), registry),
            1,
            Secret.of("0".repeat(32), registry),
            DeviceInfo.honest("test", "Windows", "11"),
        )
        val signIn =
            TelegramSignIn(
                client,
                config,
                backgroundScope,
                Logs(dir.resolve("logs"), Redactor(registry), FakeClock()).logger(LogChannel.TDLIB, "t"),
            )
        signIn.start()
        runCurrent()
        return signIn to client
    }

    private fun message(views: Int, reactions: List<Int>, replies: Int, autoDeleteIn: Double = 0.0) = obj {
        put("id", 10)
        put(
            "interaction_info",
            obj {
                put("view_count", views)
                put("reply_info", obj { put("reply_count", replies) })
                put("reactions", obj { put("reactions", buildJsonArray { reactions.forEach { n -> add(obj { put("total_count", n) }) } }) })
            },
        )
        put("auto_delete_in", autoDeleteIn)
    }

    @Test
    fun `a message's numbers are read, a missing one is gone, and a self-deleting one is marked`() {
        assertEquals(MetricRead.Seen(MessageFacts(250, 7, 3, false)), ResultFacts.read(message(250, listOf(5, 2), 3)))
        assertEquals(MetricRead.Gone, ResultFacts.read(null))
        assertEquals(MetricRead.Seen(MessageFacts(null, 0, 0, true)), ResultFacts.read(message(0, emptyList(), 0, autoDeleteIn = 86400.0)))
        assertEquals(1200, ResultFacts.members(obj { put("member_count", 1200) }))
    }

    @Test
    fun `one request reads a chat's messages, and a flood wait comes back as a wait`(): Unit = runTest {
        var flood = false
        val (s, client) = session { r ->
            when {
                r.type == "getMessages" && flood -> TdResponse.Error(420, "FLOOD_WAIT_120")
                r.type == "getMessages" -> TdResponse.Ok(
                    obj {
                        put(
                            "messages",
                            buildJsonArray {
                                add(message(10, listOf(1), 0))
                                add(JsonNull)
                            },
                        )
                    },
                )
                else -> FakeTdClient.ok()
            }
        }
        val results = TelegramResults(s)
        val read = results.read(-100, listOf(10, 11)) as ChatRead.Read
        assertEquals(MetricRead.Gone, read.messages[11L])
        assertEquals(1, client.sentTypes().count { it == "getMessages" })
        flood = true
        assertEquals(ChatRead.Wait(120), results.read(-100, listOf(10)))
    }

    @Test
    fun `the inbox gets private messages and replies to our posts, never other group talk`(): Unit = runTest {
        val (s, client) = session { r ->
            if (r.type == "getUser") TdResponse.Ok(obj { put("first_name", "Rafa") }) else FakeTdClient.ok()
        }
        val inbox = TelegramInbox(s)
        inbox.want { chat, id -> chat == -100L && id == 10L }
        val got = async { inbox.messages.take(2).toList() }
        runCurrent()
        fun newMessage(chat: Long, id: Long, replyTo: Long?) = obj {
            put("@type", "updateNewMessage")
            put(
                "message",
                obj {
                    put("id", id)
                    put("chat_id", chat)
                    put("date", 1_766_000_000)
                    put(
                        "sender_id",
                        obj {
                            put("@type", "messageSenderUser")
                            put("user_id", 55)
                        },
                    )
                    replyTo?.let { r ->
                        put(
                            "reply_to",
                            obj {
                                put("@type", "messageReplyToMessage")
                                put("message_id", r)
                            },
                        )
                    }
                    put(
                        "content",
                        obj {
                            put("@type", "messageText")
                            put("text", obj { put("text", "price?") })
                        },
                    )
                },
            )
        }
        client.push(newMessage(-100, 1, replyTo = 99))
        client.push(newMessage(-200, 2, replyTo = 10))
        client.push(newMessage(-100, 3, replyTo = 10))
        client.push(newMessage(55, 4, replyTo = null))
        runCurrent()
        val messages = got.await()
        assertEquals(listOf(3L, 4L), messages.map { it.messageId })
        assertTrue(messages[1].isPrivate)
        assertEquals("Rafa", messages[0].fromName)
        inbox.stop()
    }
}
