package autopost.telegram

import autopost.core.domain.CommunityKind
import autopost.core.domain.JoinOutcome
import autopost.core.domain.Outcome
import autopost.core.domain.SearchSource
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
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramGroupSearchTest {
    @TempDir
    lateinit var dir: Path

    private val now = Instant.parse("2026-12-21T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun obj(block: JsonObjectBuilder.() -> Unit) = buildJsonObject(block)

    private fun TestScope.search(answer: (JsonObject) -> TdResponse): Pair<TelegramGroupSearch, FakeTdClient> {
        val client = FakeTdClient { r -> if (r.type == "getMe") TdResponse.Ok(obj { put("id", 7) }) else answer(r) }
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
        client.pushAuthState("authorizationStateReady")
        runCurrent()
        return TelegramGroupSearch(signIn, clock, botReplyTimeoutMs = 5_000) to client
    }

    /** A public supergroup -1001 (@gift_hub, 1,500 members) and a channel -1002 (@coin_news). */
    private fun groups(r: JsonObject): TdResponse? = when (r.type) {
        "getChat" -> {
            val id = r["chat_id"]!!.jsonPrimitive.content.toLong()
            TdResponse.Ok(
                obj {
                    put("id", id)
                    put("title", if (id == -1001L) "Gift Hub" else "Coin News")
                    put(
                        "type",
                        obj {
                            put("@type", "chatTypeSupergroup")
                            put("supergroup_id", -id - 1000)
                            put("is_channel", id == -1002L)
                        },
                    )
                },
            )
        }
        "getSupergroup" -> {
            val sg = r["supergroup_id"]!!.jsonPrimitive.content.toLong()
            TdResponse.Ok(
                obj {
                    put("member_count", 10)
                    put("join_by_request", sg == 2L)
                    put("usernames", obj { put("active_usernames", buildJsonArray { add(if (sg == 1L) "gift_hub" else "coin_news") }) })
                },
            )
        }
        "getSupergroupFullInfo" -> TdResponse.Ok(
            obj {
                put("member_count", 1500)
                put("description", "Gift cards and coins")
            },
        )
        else -> null
    }

    @Test
    fun `a search looks each result up and keeps public supergroups and channels with their details`(): Unit = runTest {
        val (s, _) = search { r ->
            groups(r) ?: when (r.type) {
                "searchPublicChats" -> TdResponse.Ok(
                    obj {
                        put(
                            "chat_ids",
                            buildJsonArray {
                                add(-1001)
                                add(-1002)
                            },
                        )
                    },
                )
                else -> FakeTdClient.ok()
            }
        }
        val found = (s.search("gift") as Outcome.Ok).value
        assertEquals(listOf("gift_hub", "coin_news"), found.map { it.username })
        val hub = found.first()
        assertEquals(CommunityKind.SUPERGROUP, hub.kind)
        assertEquals(1500, hub.members)
        assertEquals("Gift cards and coins", hub.description)
        assertEquals(setOf(SearchSource.TELEGRAM), hub.sources)
        assertEquals(CommunityKind.CHANNEL, found[1].kind)
        assertTrue(found[1].joinByRequest)
    }

    @Test
    fun `a lookup of a person or a private chat gives nothing, and a missing name is not found`(): Unit = runTest {
        val (s, _) = search { r ->
            when (r.type) {
                "searchPublicChat" -> if (r["username"]!!.jsonPrimitive.content == "nobody") {
                    TdResponse.Error(400, "USERNAME_NOT_OCCUPIED")
                } else {
                    TdResponse.Ok(obj { put("id", 55) })
                }
                "getChat" -> TdResponse.Ok(obj { put("type", obj { put("@type", "chatTypePrivate") }) })
                else -> FakeTdClient.ok()
            }
        }
        assertNull((s.lookUp("someone", SearchSource.DIRECT) as Outcome.Ok).value)
        assertEquals(Outcome.Err(SearchError.NotFound), s.lookUp("nobody", SearchSource.DIRECT))
    }

    @Test
    fun `a join maps Telegram's answer to its outcome`(): Unit = runTest {
        var answer: TdResponse = FakeTdClient.ok()
        val (s, client) = search { r -> if (r.type == "joinChat") answer else FakeTdClient.ok() }
        assertEquals(JoinOutcome.JOINED, (s.join(-1001) as Outcome.Ok).value.outcome)
        answer = TdResponse.Error(400, "INVITE_REQUEST_SENT")
        assertEquals(JoinOutcome.REQUESTED, (s.join(-1001) as Outcome.Ok).value.outcome)
        answer = TdResponse.Error(400, "CHANNELS_TOO_MUCH")
        assertEquals(JoinOutcome.TOO_MANY_CHANNELS, (s.join(-1001) as Outcome.Ok).value.outcome)
        answer = TdResponse.Error(420, "FLOOD_WAIT_3600")
        val flood = (s.join(-1001) as Outcome.Ok).value
        assertEquals(JoinOutcome.FLOOD_WAIT, flood.outcome)
        assertEquals(3600L, flood.floodSeconds)
        assertEquals(4, client.sentTypes().count { it == "joinChat" }, "one request per press, never retried")
    }

    @Test
    fun `a bot query is one message, and its reply gives only usernames and the next-page button`(): Unit = runTest {
        val (s, client) = search { r ->
            when (r.type) {
                "searchPublicChat" -> TdResponse.Ok(obj { put("id", 900) })
                "sendMessage" -> TdResponse.Ok(obj { put("id", 1) })
                else -> FakeTdClient.ok()
            }
        }
        val asked = async { s.askBot(SearchSource.SEMAGRAM, "gift cards") }
        runCurrent()
        client.push(
            obj {
                put("@type", "updateMessageSendSucceeded")
                put("old_message_id", 1)
                put("message", obj { put("id", 2) })
            },
        )
        client.push(botReply(chatId = 900, id = 3))
        runCurrent()
        val page = (asked.await() as Outcome.Ok).value
        assertEquals(listOf("gift_hub", "coin_news"), page.usernames)
        assertEquals("cGFnZTI=", page.nextButton)
        assertEquals(1, client.sentTypes().count { it == "sendMessage" })
    }

    @Test
    fun `only the bot's chat is read while a press waits, and More reads only what came after the press`(): Unit = runTest {
        var page2 = false
        val (s, client) = search { r ->
            when (r.type) {
                "searchPublicChat" -> TdResponse.Ok(obj { put("id", 900) })
                "sendMessage" -> TdResponse.Ok(obj { put("id", 1) })
                "getMessage" -> TdResponse.Ok(
                    obj {
                        put("id", 3)
                        put("chat_id", 900)
                        put(
                            "content",
                            obj {
                                put("@type", "messageText")
                                put("text", obj { put("text", if (page2) "@page_two_group" else "@gift_hub") })
                            },
                        )
                    },
                )
                else -> FakeTdClient.ok()
            }
        }
        // Another chat's message, while nothing waits: never passed on (guardrail 10).
        client.push(botReply(chatId = 555, id = 9))
        val asked = async { s.askBot(SearchSource.SEMAGRAM, "gift cards") }
        runCurrent()
        client.push(botReply(chatId = 555, id = 10))
        client.push(
            obj {
                put("@type", "updateMessageSendSucceeded")
                put("old_message_id", 1)
                put("message", obj { put("id", 2) })
            },
        )
        client.push(botReply(chatId = 900, id = 3))
        runCurrent()
        val first = (asked.await() as Outcome.Ok).value
        assertEquals(900, first.chatId)

        // An edit of the bot's message from before the press is not the next page.
        client.push(
            obj {
                put("@type", "updateMessageContent")
                put("chat_id", 900)
                put("message_id", 3)
            },
        )
        runCurrent()
        val more = async { s.moreFromBot(first) }
        runCurrent()
        page2 = true
        client.push(
            obj {
                put("@type", "updateMessageContent")
                put("chat_id", 900)
                put("message_id", 3)
            },
        )
        runCurrent()
        assertEquals(listOf("page_two_group"), (more.await() as Outcome.Ok).value.usernames)
        assertEquals(1, client.sentTypes().count { it == "getCallbackQueryAnswer" })
    }

    @Test
    fun `an admin request never goes to a bot or a group`(): Unit = runTest {
        val (s, client) = search { r ->
            when (r.type) {
                "searchPublicChat" -> TdResponse.Ok(
                    obj {
                        put("id", 77)
                        put(
                            "type",
                            obj {
                                put("@type", "chatTypePrivate")
                                put("user_id", 77)
                            },
                        )
                    },
                )
                "getUser" -> TdResponse.Ok(obj { put("type", obj { put("@type", "userTypeBot") }) })
                else -> FakeTdClient.ok()
            }
        }
        assertEquals(Outcome.Err(SearchError.NotAPerson), s.sendAdminRequest("@some_bot", "Hello"))
        assertTrue("sendMessage" !in client.sentTypes())
    }

    @Test
    fun `a bot's ads and its own links are dropped`() {
        val page = BotUpdates.page(SearchSource.EN_SEARCH, 900, botReply(900, 3)["message"] as JsonObject)!!
        assertTrue("cheap_followers" !in page.usernames)
        assertTrue(page.usernames.none { it.endsWith("bot") })
        assertIs<String>(page.nextButton)
    }

    private fun botReply(chatId: Long, id: Long) = obj {
        put("@type", "updateNewMessage")
        put(
            "message",
            obj {
                put("id", id)
                put("chat_id", chatId)
                put("is_outgoing", false)
                put("date", now.epochSecond)
                put("content", replyContent())
                put("reply_markup", nextButton())
            },
        )
    }

    private fun replyContent() = obj {
        put("@type", "messageText")
        put(
            "text",
            obj {
                put("text", "1. Gift Hub @gift_hub\n#ad @cheap_followers\nMore: @SemagramBot")
                put(
                    "entities",
                    buildJsonArray {
                        add(
                            obj {
                                put(
                                    "type",
                                    obj {
                                        put("@type", "textEntityTypeTextUrl")
                                        put("url", "https://t.me/coin_news")
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
    }

    private fun nextButton() = obj {
        put("@type", "replyMarkupInlineKeyboard")
        put(
            "rows",
            buildJsonArray {
                add(
                    buildJsonArray {
                        add(
                            obj {
                                put("text", "Next »")
                                put(
                                    "type",
                                    obj {
                                        put("@type", "inlineKeyboardButtonTypeCallback")
                                        put("data", "cGFnZTI=")
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
    }
}
