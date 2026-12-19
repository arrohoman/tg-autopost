package autopost.telegram

import autopost.core.logging.LogChannel
import autopost.core.logging.Logs
import autopost.core.secrets.Redactor
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretRegistry
import autopost.testing.FakeClock
import autopost.testing.FakeTdClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramPostingTest {
    @TempDir
    lateinit var dir: Path

    private val now = Instant.parse("2026-12-21T10:00:00Z")

    private fun obj(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject(block)

    private fun TestScope.session(answer: (JsonObject) -> TdResponse): Pair<TelegramPosting, FakeTdClient> {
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
        return TelegramPosting(signIn, sendTimeoutMs = 5_000) to client
    }

    private fun sentMessage(id: Long) = TdResponse.Ok(
        obj {
            put("@type", "message")
            put("id", id)
        },
    )

    @Test
    fun `a send waits for TDLib's result and reports the final message`(): Unit = runTest {
        val (posting, client) = session { r -> if (r.type == "sendMessage") sentMessage(5) else FakeTdClient.ok() }
        assertTrue(posting.onTestDc)
        val result = async { posting.send(-100, "Hola", null) }
        runCurrent()
        client.push(
            obj {
                put("@type", "updateMessageSendSucceeded")
                put("old_message_id", 5)
                put("message", obj { put("id", 77) })
            },
        )
        runCurrent()
        assertEquals(PostingResult.Sent(77), result.await())
        val sent = client.lastSent("sendMessage")!!
        val content = sent["input_message_content"]!!.jsonObject
        assertEquals("inputMessageText", content["@type"]!!.jsonPrimitive.content)
        assertEquals("Hola", content["text"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertNull(content["text"]!!.jsonObject["entities"], "plain text: no formatting a product name could inject")
    }

    @Test
    fun `a photo goes with the words as its caption, and a failed send carries Telegram's error`(): Unit = runTest {
        val (posting, client) = session { r -> if (r.type == "sendMessage") sentMessage(9) else FakeTdClient.ok() }
        val result = async { posting.send(-100, "Hola", dir.resolve("post.png")) }
        runCurrent()
        client.push(
            obj {
                put("@type", "updateMessageSendFailed")
                put("old_message_id", 9)
                put(
                    "error",
                    obj {
                        put("code", 429)
                        put("message", "Too Many Requests: retry after 30")
                    },
                )
            },
        )
        runCurrent()
        assertEquals(PostingResult.Failed(429, "Too Many Requests: retry after 30"), result.await())
        val content = client.lastSent("sendMessage")!!["input_message_content"]!!.jsonObject
        assertEquals("inputMessagePhoto", content["@type"]!!.jsonPrimitive.content)
        assertEquals("Hola", content["caption"]!!.jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an error on the send itself is reported, and no result in time is no answer`(): Unit = runTest {
        val (posting, _) = session { r ->
            if (r.type ==
                "sendMessage"
            ) {
                TdResponse.Error(400, "CHAT_WRITE_FORBIDDEN")
            } else {
                FakeTdClient.ok()
            }
        }
        assertEquals(PostingResult.Failed(400, "CHAT_WRITE_FORBIDDEN"), posting.send(-100, "Hola", null))
        val (silent, _) = session { r -> if (r.type == "sendMessage") sentMessage(3) else FakeTdClient.ok() }
        assertEquals(PostingResult.NoAnswer, silent.send(-100, "Hola", null))
    }

    @Test
    fun `typing is shown and taken away with a chat action`(): Unit = runTest {
        val (posting, client) = session { FakeTdClient.ok() }
        posting.typing(-100, on = true)
        posting.typing(-100, on = false)
        val actions = client.sent.filter { it.type == "sendChatAction" }.map { it["action"]!!.jsonObject["@type"]!!.jsonPrimitive.content }
        assertEquals(listOf("chatActionTyping", "chatActionCancel"), actions)
    }

    @Test
    fun `the chat is read to find our own post with the exact words`(): Unit = runTest {
        val history = obj {
            put("@type", "messages")
            put(
                "messages",
                buildJsonArray {
                    add(
                        obj {
                            put("is_outgoing", false)
                            put("date", now.epochSecond)
                            put(
                                "content",
                                obj {
                                    put("@type", "messageText")
                                    put("text", obj { put("text", "Hola") })
                                },
                            )
                        },
                    )
                    add(
                        obj {
                            put("is_outgoing", true)
                            put("date", now.epochSecond)
                            put(
                                "content",
                                obj {
                                    put("@type", "messagePhoto")
                                    put("caption", obj { put("text", "Hola") })
                                },
                            )
                        },
                    )
                },
            )
        }
        val (posting, _) = session { r -> if (r.type == "getChatHistory") TdResponse.Ok(history) else FakeTdClient.ok() }
        assertEquals(true, posting.findSent(-100, "Hola", now.minusSeconds(60)))
        assertEquals(false, posting.findSent(-100, "Hola!", now.minusSeconds(60)))
        assertEquals(false, posting.findSent(-100, "Hola", now.plusSeconds(3600)), "an older post is not this one")
        val (blind, _) = session { r -> if (r.type == "getChatHistory") TdResponse.Error(400, "CHANNEL_PRIVATE") else FakeTdClient.ok() }
        assertNull(blind.findSent(-100, "Hola", now))
    }

    @Test
    fun `a failed local copy is not a sent post, a pending one cannot be told, and words are compared trimmed`(): Unit = runTest {
        val now = Instant.parse("2026-12-20T10:00:00Z")
        fun msg(text: String, state: String?) = obj {
            put("is_outgoing", true)
            put("date", now.epochSecond)
            if (state != null) put("sending_state", obj { put("@type", state) })
            put(
                "content",
                obj {
                    put("@type", "messageText")
                    put("text", obj { put("text", text) })
                },
            )
        }
        val since = now.minusSeconds(60)
        assertEquals(SentMatch.NO, PostingFacts.match(msg("Hola", "messageSendingStateFailed"), "Hola", since))
        assertEquals(SentMatch.PENDING, PostingFacts.match(msg("Hola", "messageSendingStatePending"), "Hola", since))
        assertEquals(SentMatch.SENT, PostingFacts.match(msg("Hola", null), "Hola\n", since))
        assertEquals(SentMatch.SENT, PostingFacts.match(msg("Hola", null), "  Hola ", since))

        fun historyOf(vararg m: kotlinx.serialization.json.JsonObject) = obj {
            put("messages", kotlinx.serialization.json.buildJsonArray { m.forEach { add(it) } })
        }
        val failed = historyOf(msg("Hola", "messageSendingStateFailed"))
        val (afterFailure, _) = session { r -> if (r.type == "getChatHistory") TdResponse.Ok(failed) else FakeTdClient.ok() }
        assertEquals(false, afterFailure.findSent(-100, "Hola", since))
        val pending = historyOf(msg("Hola", "messageSendingStatePending"))
        val (onItsWay, _) = session { r -> if (r.type == "getChatHistory") TdResponse.Ok(pending) else FakeTdClient.ok() }
        assertNull(onItsWay.findSent(-100, "Hola", since))
    }

    @Test
    fun `chat facts read membership, rights and slow mode`() {
        val member = obj { put("@type", "chatMemberStatusMember") }
        val rights = obj {
            put("can_send_basic_messages", true)
            put("can_send_photos", false)
        }
        val f = PostingFacts.of(member, rights, now)
        assertTrue(f.isMember && f.canSend)
        assertFalse(f.canSendPhotos)
        assertEquals(now, f.slowModeUntil)
        val admin = PostingFacts.of(obj { put("@type", "chatMemberStatusAdministrator") }, rights, now)
        assertTrue(admin.canSendPhotos)
        assertNull(admin.slowModeUntil, "admins are not slowed")
        assertFalse(PostingFacts.of(obj { put("@type", "chatMemberStatusLeft") }, rights, null).isMember)
        val restricted = obj {
            put("@type", "chatMemberStatusRestricted")
            put("is_member", true)
            put("permissions", obj { put("can_send_basic_messages", false) })
        }
        assertFalse(PostingFacts.of(restricted, rights, null).canSend)
        assertEquals(now.plusSeconds(31), PostingFacts.slowModeUntil(obj { put("slow_mode_delay_expires_in", 30.0) }, now))
        assertNull(PostingFacts.slowModeUntil(obj { put("slow_mode_delay_expires_in", 0.0) }, now))
    }
}
