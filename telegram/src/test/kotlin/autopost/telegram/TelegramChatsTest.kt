package autopost.telegram

import autopost.core.domain.CommunityKind
import autopost.core.domain.JoinedChat
import autopost.core.domain.Outcome
import autopost.core.logging.LogChannel
import autopost.core.logging.Logs
import autopost.core.secrets.Redactor
import autopost.core.secrets.Secret
import autopost.core.secrets.SecretRegistry
import autopost.testing.FakeClock
import autopost.testing.FakeTdClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramChatsTest {
    @TempDir
    lateinit var dir: Path

    /** A pretend Telegram: chats by id, each with its type, and the groups behind them. */
    private class World {
        val chats = mutableMapOf<Long, JsonObject>()
        val basicGroups = mutableMapOf<Long, JsonObject>()
        val supergroups = mutableMapOf<Long, JsonObject>()
        var main = listOf<Long>()
        var archive = listOf<Long>()
        var loadChatsReply: (Int) -> TdResponse = { TdResponse.Error(404, "Not Found") }
        var loadCalls = 0

        fun answer(req: JsonObject): TdResponse = when (req.type) {
            "loadChats" -> loadChatsReply(++loadCalls)
            "getChats" -> chatIds(req)
            else -> lookup(req)
        }

        private fun chatIds(req: JsonObject): TdResponse {
            val list = req["chat_list"]!!.jsonObject.type
            val ids = if (list == "chatListMain") main else archive
            return ok { put("chat_ids", buildJsonArray { ids.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }) }
        }

        private fun lookup(req: JsonObject): TdResponse = when (req.type) {
            "getChat" -> chats[req["chat_id"]!!.jsonPrimitive.long]?.let { TdResponse.Ok(it) } ?: TdResponse.Error(400, "Chat not found")
            "getBasicGroup" -> basicGroups[req["basic_group_id"]!!.jsonPrimitive.long]?.let { TdResponse.Ok(it) }
                ?: TdResponse.Error(400, "Group not found")
            "getSupergroup" -> supergroups[req["supergroup_id"]!!.jsonPrimitive.long]?.let { TdResponse.Ok(it) }
                ?: TdResponse.Error(400, "Supergroup not found")
            else -> FakeTdClient.ok()
        }

        fun ok(fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = TdResponse.Ok(buildJsonObject(fields))

        fun status(type: String, isMember: Boolean? = null) = buildJsonObject {
            put("@type", type)
            isMember?.let { put("is_member", it) }
        }

        fun supergroup(chatId: Long, title: String, channel: Boolean, username: String?, status: String = "chatMemberStatusMember") {
            val id = -chatId
            chats[chatId] = buildJsonObject {
                put("@type", "chat")
                put("title", title)
                put(
                    "type",
                    buildJsonObject {
                        put("@type", "chatTypeSupergroup")
                        put("supergroup_id", id)
                        put("is_channel", channel)
                    },
                )
            }
            supergroups[id] = buildJsonObject {
                put("@type", "supergroup")
                put("status", status(status))
                put(
                    "usernames",
                    buildJsonObject {
                        put("active_usernames", buildJsonArray { username?.let { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    },
                )
            }
        }

        fun basic(chatId: Long, title: String, upgradedTo: Long = 0, status: String = "chatMemberStatusMember") {
            chats[chatId] = buildJsonObject {
                put("@type", "chat")
                put("title", title)
                put(
                    "type",
                    buildJsonObject {
                        put("@type", "chatTypeBasicGroup")
                        put("basic_group_id", -chatId)
                    },
                )
            }
            basicGroups[-chatId] = buildJsonObject {
                put("@type", "basicGroup")
                put("status", status(status))
                put("upgraded_to_supergroup_id", upgradedTo)
            }
        }

        fun private(chatId: Long) {
            chats[chatId] = buildJsonObject {
                put("@type", "chat")
                put("title", "A person")
                put(
                    "type",
                    buildJsonObject {
                        put("@type", "chatTypePrivate")
                        put("user_id", chatId)
                    },
                )
            }
        }
    }

    private fun TestScope.signedIn(world: World, ready: Boolean = true): Pair<TelegramSignIn, FakeTdClient> {
        val client = FakeTdClient { world.answer(it) }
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
        if (ready) {
            client.pushAuthState("authorizationStateWaitTdlibParameters")
            client.pushAuthState("authorizationStateReady")
            runCurrent()
        }
        return signIn to client
    }

    @Test
    fun `groups and channels are read from both lists, private chats and left groups are not`(): Unit = runTest {
        val w = World()
        w.supergroup(-1001, "Gamers", channel = false, username = "gamers")
        w.supergroup(-1002, "Deals channel", channel = true, username = null)
        w.supergroup(-1003, "Left group", channel = false, username = "left", status = "chatMemberStatusLeft")
        w.basic(-77, "Small group")
        w.private(42)
        w.main = listOf(-1001, 42, -1003, -77)
        w.archive = listOf(-1002)
        val (signIn, _) = signedIn(w)

        val result = signIn.joinedChats() as Outcome.Ok
        assertTrue(result.value.complete)
        assertEquals(
            setOf(
                JoinedChat(-1001, "Gamers", "gamers", CommunityKind.SUPERGROUP),
                JoinedChat(-1002, "Deals channel", null, CommunityKind.CHANNEL),
                JoinedChat(-77, "Small group", null, CommunityKind.BASIC_GROUP),
            ),
            result.value.chats.toSet(),
        )
    }

    @Test
    fun `an upgraded basic group points to its new supergroup, even when it left the lists`(): Unit = runTest {
        val w = World()
        w.basic(-77, "Old group", upgradedTo = 9_999)
        w.basic(-88, "Gone from the lists", upgradedTo = 5_555)
        w.main = listOf(-77)
        val (signIn, _) = signedIn(w)

        val chats = (signIn.joinedChats(knownBasicGroups = listOf(-77, -88)) as Outcome.Ok).value.chats
        assertEquals(-1_000_000_009_999L, chats.single { it.chatId == -77L }.upgradedToChatId)
        assertEquals(-1_000_000_005_555L, chats.single { it.chatId == -88L }.upgradedToChatId)
    }

    @Test
    fun `a flood wait stops the read at once and nothing is retried`(): Unit = runTest {
        val w = World()
        w.loadChatsReply = { TdResponse.Error(429, "Too Many Requests: retry after 30") }
        val (signIn, client) = signedIn(w)

        assertEquals(Outcome.Err(ChatsError.FloodWait(30)), signIn.joinedChats())
        assertEquals(1, client.sentTypes().count { it == "loadChats" })
        assertTrue("getChats" !in client.sentTypes())
    }

    @Test
    fun `nothing is read before the account is signed in`(): Unit = runTest {
        val (signIn, client) = signedIn(World(), ready = false)
        val before = client.sent.size
        assertEquals(Outcome.Err(ChatsError.NotSignedIn), signIn.joinedChats())
        assertEquals(before, client.sent.size)
    }

    @Test
    fun `a list that never says it is complete is reported as incomplete`(): Unit = runTest {
        val w = World()
        w.loadChatsReply = { FakeTdClient.ok() }
        val (signIn, _) = signedIn(w)
        val result = (signIn.joinedChats() as Outcome.Ok).value
        assertEquals(false, result.complete, "so no group is marked as left from a partial list")
    }
}
