package autopost.approvalbot

import autopost.core.domain.Outcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BotJsonTest {
    @Test
    fun `a good reply gives its result and errors become typed`() {
        assertIs<Outcome.Ok<*>>(BotJson.result(200, """{"ok":true,"result":{"username":"b"}}"""))
        assertEquals(
            Outcome.Err(BotError.TooFast(17)),
            BotJson.result(429, """{"ok":false,"error_code":429,"parameters":{"retry_after":17}}"""),
        )
        assertEquals(
            Outcome.Err(BotError.Unauthorized),
            BotJson.result(401, """{"ok":false,"error_code":401,"description":"Unauthorized"}"""),
        )
        assertEquals(Outcome.Err(BotError.Blocked), BotJson.result(403, """{"ok":false,"error_code":403,"description":"blocked"}"""))
        assertIs<Outcome.Err<BotError.Api>>(BotJson.result(502, "<html>bad gateway</html>"))
    }

    @Test
    fun `updates read messages and presses, and odd ones are skipped`() {
        val text = """[
            {"update_id":10,"message":{"message_id":3,"chat":{"id":77,"type":"private"},"from":{"id":77,"is_bot":false},"text":"/queue"}},
            {"update_id":11,"callback_query":{"id":"q1","from":{"id":77,"is_bot":false},"message":{"message_id":4,"chat":{"id":77}},"data":"k:5"}},
            {"update_id":12,"message":{"message_id":5,"chat":{"id":-100,"type":"supergroup"},"from":{"id":8,"is_bot":false},"text":"hi"}},
            {"no_id":true}
        ]"""
        val updates = Json.parseToJsonElement(text).jsonArray.mapNotNull { BotJson.update(it.jsonObject) }
        assertEquals(3, updates.size)
        assertEquals(BotMessage(3, 77, true, BotUser(77, false), "/queue"), updates[0].message)
        assertEquals(BotPress("q1", BotUser(77, false), 77, 4, "k:5"), updates[1].press)
        assertEquals(false, updates[2].message?.privateChat)
    }

    @Test
    fun `the keyboard is inline buttons with callback data`() {
        val k = BotJson.keyboard(listOf(listOf(BotKey("Approve", "a:1:0123456789abcdef"))))
        assertTrue(k.toString().contains(""""callback_data":"a:1:0123456789abcdef""""))
    }
}
