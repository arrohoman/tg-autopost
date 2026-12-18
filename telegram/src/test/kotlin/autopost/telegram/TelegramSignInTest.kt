package autopost.telegram

import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.SignInState
import autopost.core.domain.SignInStep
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
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import java.util.HexFormat
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramSignInTest {
    @TempDir
    lateinit var dir: Path

    private val registry = SecretRegistry.process
    private val dbKeyHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    private val apiHash = "0123456789abcdef0123456789abcdef"
    private val phone = "+447700900111"

    private fun config() = TdlibConfig(
        useTestDc = true,
        folder = AccountFolder.forAccount(dir.resolve("telegram"), 7),
        databaseKey = Secret.of(dbKeyHex, registry),
        apiId = 123456,
        apiHash = Secret.of(apiHash, registry),
        device = DeviceInfo.honest("0.0.1", "Windows 11", "10.0"),
    )

    private class Harness(
        val client: FakeTdClient,
        val signIn: TelegramSignIn,
        val statuses: MutableList<AccountAuthStatus>,
        val readyIds: MutableList<Long>,
    )

    private fun TestScope.harness(client: FakeTdClient = FakeTdClient()): Harness {
        val statuses = mutableListOf<AccountAuthStatus>()
        val readyIds = mutableListOf<Long>()
        val logs = Logs(dir.resolve("logs"), Redactor(registry), FakeClock())
        val signIn = TelegramSignIn(
            client,
            config(),
            backgroundScope,
            logs.logger(LogChannel.TDLIB, "signin"),
            onReady = { readyIds += it },
            onStatus = { statuses += it },
        )
        signIn.start()
        // As with real TDLib: the first request goes out before any update arrives.
        runCurrent()
        return Harness(client, signIn, statuses, readyIds)
    }

    private fun logText(): String = dir.resolve("logs").listDirectoryEntries().joinToString("\n") { it.readText() }

    @Test
    fun `parameters are sent once TDLib asks, honestly and on the test DC`(): Unit = runTest {
        val h = harness()
        h.client.pushAuthState("authorizationStateWaitTdlibParameters")
        runCurrent()
        assertEquals("getOption", h.client.sentTypes().first())
        val p = assertNotNull(h.client.lastSent("setTdlibParameters"))
        assertTrue(p["use_test_dc"]!!.jsonPrimitive.boolean)
        assertEquals(123456, p["api_id"]!!.jsonPrimitive.int)
        assertEquals(apiHash, p["api_hash"]!!.jsonPrimitive.content)
        assertEquals(
            Base64.getEncoder().encodeToString(HexFormat.of().parseHex(dbKeyHex)),
            p["database_encryption_key"]!!.jsonPrimitive.content,
        )
        assertFalse(p["use_secret_chats"]!!.jsonPrimitive.boolean)
        assertEquals("autopost 0.0.1 (unofficial)", p["application_version"]!!.jsonPrimitive.content)
        assertEquals("Desktop PC", p["device_model"]!!.jsonPrimitive.content)
        assertEquals("Windows 11 10.0", p["system_version"]!!.jsonPrimitive.content)
        assertTrue(p["database_directory"]!!.jsonPrimitive.content.contains("account-7"))
    }

    @Test
    fun `phone, code and password lead to ready and the account id`(): Unit = runTest {
        val client = FakeTdClient { req ->
            if (req.type == "getMe") {
                TdResponse.Ok(
                    buildJsonObject {
                        put("@type", "user")
                        put("id", 5550001L)
                    },
                )
            } else {
                FakeTdClient.ok()
            }
        }
        val h = harness(client)
        client.pushAuthState("authorizationStateWaitTdlibParameters")
        client.pushAuthState("authorizationStateWaitPhoneNumber")
        runCurrent()
        assertEquals(null, h.signIn.submitPhoneNumber(phone))
        assertEquals(phone, client.lastSent("setAuthenticationPhoneNumber")!!["phone_number"]!!.jsonPrimitive.content)

        client.pushAuthState("authorizationStateWaitCode") {
            put(
                "code_info",
                buildJsonObject {
                    put("type", buildJsonObject { put("@type", "authenticationCodeTypeTelegramMessage") })
                    put("timeout", 60)
                },
            )
        }
        runCurrent()
        assertEquals(SignInState.WaitCode("authenticationCodeTypeTelegramMessage", 60), h.signIn.view.value.state)
        assertEquals(null, h.signIn.submitCode("22222"))

        client.pushAuthState("authorizationStateWaitPassword") { put("password_hint", "pet name") }
        runCurrent()
        assertEquals(SignInState.WaitPassword("pet name"), h.signIn.view.value.state)
        assertEquals(null, h.signIn.submitPassword("correct horse"))

        client.pushAuthState("authorizationStateReady")
        runCurrent()
        assertEquals(AccountAuthStatus.READY, h.signIn.view.value.status)
        assertEquals(listOf(5550001L), h.readyIds)
        assertEquals(AccountAuthStatus.READY, h.statuses.last())

        // Nothing the person typed, and no secret, reaches the log.
        val text = logText()
        for (leak in listOf(
            phone,
            "447700900111",
            "22222",
            "correct horse",
            apiHash,
            dbKeyHex,
        )) {
            assertFalse(text.contains(leak), "leaked $leak")
        }
        assertTrue(text.contains("WAIT_CODE"))
    }

    @Test
    fun `actions for another step are refused without sending`(): Unit = runTest {
        val h = harness()
        h.client.pushAuthState("authorizationStateWaitPhoneNumber")
        runCurrent()
        assertEquals(SignInError.WrongStep(SignInStep.WAIT_PHONE_NUMBER), h.signIn.submitCode("12345"))
        assertFalse("checkAuthenticationCode" in h.client.sentTypes())
    }

    @Test
    fun `telegram errors are shown to the person`(): Unit = runTest {
        val client = FakeTdClient { req ->
            if (req.type == "checkAuthenticationCode") TdResponse.Error(400, "PHONE_CODE_INVALID") else FakeTdClient.ok()
        }
        val h = harness(client)
        client.pushAuthState("authorizationStateWaitPhoneNumber")
        runCurrent()
        h.signIn.submitPhoneNumber(phone)
        client.pushAuthState("authorizationStateWaitCode")
        runCurrent()
        assertEquals(SignInError.Telegram(400, "PHONE_CODE_INVALID"), h.signIn.submitCode("00000"))
        assertEquals("PHONE_CODE_INVALID", h.signIn.view.value.lastError)
    }

    @Test
    fun `registration stops the sign-in and closes the client`(): Unit = runTest {
        val h = harness()
        listOf("authorizationStateWaitPhoneNumber", "authorizationStateWaitCode", "authorizationStateWaitRegistration").forEach {
            h.client.pushAuthState(it)
        }
        runCurrent()
        assertEquals(SignInState.RegistrationRequired, h.signIn.view.value.state)
        assertEquals(AccountAuthStatus.STOPPED, h.signIn.view.value.status)
        assertEquals("close", h.client.sentTypes().last())
        assertFalse("registerUser" in h.client.sentTypes(), "the app never creates accounts")
    }

    @Test
    fun `premium purchase stops the sign-in and closes the client`(): Unit = runTest {
        val h = harness()
        listOf("authorizationStateWaitPhoneNumber", "authorizationStateWaitPremiumPurchase").forEach { h.client.pushAuthState(it) }
        runCurrent()
        assertEquals(SignInState.PremiumRequired, h.signIn.view.value.state)
        assertEquals(AccountAuthStatus.STOPPED, h.signIn.view.value.status)
        assertEquals("close", h.client.sentTypes().last())
    }

    @Test
    fun `a session closed elsewhere pauses the account`(): Unit = runTest {
        val h = harness()
        listOf(
            "authorizationStateWaitTdlibParameters",
            "authorizationStateReady",
            "authorizationStateLoggingOut",
            "authorizationStateClosing",
            "authorizationStateClosed",
        ).forEach { h.client.pushAuthState(it) }
        runCurrent()
        assertEquals(AccountAuthStatus.SIGNED_OUT_ELSEWHERE, h.signIn.view.value.status)
        assertEquals(AccountAuthStatus.SIGNED_OUT_ELSEWHERE, h.statuses.last())
    }

    @Test
    fun `the owner's sign-out is a normal sign-out`(): Unit = runTest {
        val h = harness()
        listOf("authorizationStateWaitTdlibParameters", "authorizationStateReady").forEach { h.client.pushAuthState(it) }
        runCurrent()
        assertEquals(null, h.signIn.logOut())
        listOf("authorizationStateLoggingOut", "authorizationStateClosing", "authorizationStateClosed").forEach {
            h.client.pushAuthState(it)
        }
        runCurrent()
        assertEquals(AccountAuthStatus.SIGNED_OUT, h.signIn.view.value.status)
        assertTrue(h.signIn.sawLoggingOut, "TDLib reported the logout, so it is real")
    }

    @Test
    fun `an unexpected step holds the account and closes the client`(): Unit = runTest {
        val h = harness()
        listOf("authorizationStateWaitTdlibParameters", "authorizationStateReady", "authorizationStateWaitCode").forEach {
            h.client.pushAuthState(it)
        }
        runCurrent()
        assertEquals(SignInStep.READY, h.signIn.view.value.state.step)
        assertTrue(h.signIn.view.value.fault.orEmpty().contains("READY -> WAIT_CODE"))
        assertEquals("close", h.client.sentTypes().last())
    }

    @Test
    fun `closing twice sends one close, never waits on a client that is gone, and says whether TDLib confirmed`(): Unit = runTest {
        val h = harness()
        h.client.pushAuthState("authorizationStateWaitTdlibParameters")
        h.client.pushAuthState("authorizationStateWaitPhoneNumber")
        runCurrent()
        // TDLib never answers the close with Closed in this test.
        assertFalse(h.signIn.close(waitMs = 5_000))
        assertTrue(h.signIn.disposed)
        assertFalse(h.signIn.close(waitMs = 5_000), "a second close gives the same answer at once")
        assertEquals(1, h.client.sentTypes().count { it == "close" })
        assertTrue(h.client.closed)
    }

    @Test
    fun `a close that TDLib confirms is reported as closed`(): Unit = runTest {
        val h = harness()
        h.client.pushAuthState("authorizationStateWaitPhoneNumber")
        runCurrent()
        val result = async { h.signIn.close(waitMs = 5_000) }
        runCurrent()
        listOf("authorizationStateClosing", "authorizationStateClosed").forEach { h.client.pushAuthState(it) }
        runCurrent()
        assertTrue(result.await())
    }

    @Test
    fun `a session we close ourselves is not reported as ended elsewhere`(): Unit = runTest {
        val h = harness()
        listOf("authorizationStateWaitTdlibParameters", "authorizationStateReady").forEach { h.client.pushAuthState(it) }
        runCurrent()
        val result = async { h.signIn.close(waitMs = 5_000) }
        runCurrent()
        listOf("authorizationStateClosing", "authorizationStateClosed").forEach { h.client.pushAuthState(it) }
        runCurrent()
        assertTrue(result.await())
        assertEquals(AccountAuthStatus.READY, h.signIn.view.value.status, "the account is still signed in on Telegram")
        assertFalse(AccountAuthStatus.SIGNED_OUT_ELSEWHERE in h.statuses)
        assertFalse(AccountAuthStatus.SIGNED_OUT in h.statuses)
    }

    @Test
    fun `parser knows every authorization state of the pinned TDLib`() {
        val types = listOf(
            "WaitTdlibParameters", "WaitPhoneNumber", "WaitPremiumPurchase", "WaitEmailAddress", "WaitEmailCode", "WaitCode",
            "WaitOtherDeviceConfirmation", "WaitRegistration", "WaitPassword", "Ready", "LoggingOut", "Closing", "Closed",
        )
        val steps = types.map { t ->
            assertNotNull(parseAuthorizationState(buildJsonObject { put("@type", "authorizationState$t") }), t).step
        }
        assertEquals(SignInStep.entries.toSet(), steps.toSet())
        assertEquals(null, parseAuthorizationState(buildJsonObject { put("@type", "authorizationStateSomethingNew") }))
    }

    @Test
    fun `config never prints its secrets`() {
        val text = config().toString()
        assertFalse(text.contains(apiHash))
        assertFalse(text.contains("123456"))
        assertIs<String>(text)
    }
}
