package autopost.telegram

import autopost.core.domain.AccountAuthStatus
import autopost.core.domain.Outcome
import autopost.core.domain.SignInStep
import autopost.core.logging.LogChannel
import autopost.core.logging.Logs
import autopost.core.secrets.Redactor
import autopost.core.secrets.Secret
import autopost.core.secrets.randomKeySecret
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Signs a test account in and out on Telegram's TEST servers with the real tdjson.dll.
 * Runs only when given everything it needs (the "Test DC sign-in" workflow, started by hand):
 *   -Pautopost.tdjson=path\to\tdjson.dll, and TG_TEST_API_ID, TG_TEST_API_HASH, TG_TEST_PHONE.
 * TG_TEST_PHONE must be an existing test-DC account (99966XYYYY); its code is X five times unless
 * TG_TEST_CODE says otherwise. The app never registers accounts, so an unregistered number fails.
 */
class TestDcSignInTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a test account signs in and out on the test DC`(): Unit = runBlocking {
        val dll = System.getProperty("autopost.tdjson")
        val apiId = System.getenv("TG_TEST_API_ID")?.toIntOrNull()
        val apiHash = System.getenv("TG_TEST_API_HASH")
        val phone = System.getenv("TG_TEST_PHONE")
        assumeTrue(!dll.isNullOrBlank() && apiId != null && !apiHash.isNullOrBlank() && !phone.isNullOrBlank(), "test DC inputs not given")
        val digits = phone!!.filter(Char::isDigit)
        require(digits.startsWith("99966") && digits.length == 10) { "TG_TEST_PHONE must be a test-DC number (99966XYYYY)" }
        val code = System.getenv("TG_TEST_CODE") ?: digits[5].toString().repeat(5)

        System.setProperty("jna.library.path", Path.of(dll!!).toAbsolutePath().parent.toString())
        val engine = (NativeTdJson.load() as Outcome.Ok).value
        val logs = Logs(dir.resolve("logs"), Redactor(), Clock.systemUTC())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        TdJsonRuntime(engine).use { runtime ->
            val config = TdlibConfig(
                useTestDc = true,
                folder = AccountFolder.forAccount(dir.resolve("telegram"), 1),
                databaseKey = randomKeySecret(),
                apiId = apiId!!,
                apiHash = Secret.of(apiHash!!),
                device = DeviceInfo.honest("integration-test"),
            )
            val signIn = TelegramSignIn(runtime.newClient(), config, scope, logs.logger(LogChannel.TDLIB, "testdc"))
            signIn.start()
            withTimeout(TIMEOUT_MS) {
                signIn.view.first { it.state.step == SignInStep.WAIT_PHONE_NUMBER }
                assertEquals(null, signIn.submitPhoneNumber(phone))
                val afterPhone = signIn.view.first { it.state.step != SignInStep.WAIT_PHONE_NUMBER }
                assertEquals(SignInStep.WAIT_CODE, afterPhone.state.step, "unexpected step after phone: ${afterPhone.state}")
                assertEquals(null, signIn.submitCode(code))
                val afterCode = signIn.view.first { it.state.step != SignInStep.WAIT_CODE }
                assertNotEquals(
                    SignInStep.REGISTRATION_REQUIRED,
                    afterCode.state.step,
                    "TG_TEST_PHONE has no test-DC account; the app does not register",
                )
                assertEquals(AccountAuthStatus.READY, signIn.view.first { it.status != AccountAuthStatus.SIGNING_IN }.status)

                assertEquals(null, signIn.logOut())
                assertEquals(AccountAuthStatus.SIGNED_OUT, signIn.view.first { it.state.step == SignInStep.CLOSED }.status)
            }
        }
        scope.cancel()
    }

    private companion object {
        const val TIMEOUT_MS = 120_000L
    }
}
