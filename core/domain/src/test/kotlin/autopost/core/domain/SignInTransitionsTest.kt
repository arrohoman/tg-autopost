package autopost.core.domain

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SignInTransitionsTest {
    @Test
    fun `every step has an entry in the table`() {
        assertEquals(SignInStep.entries.toSet(), SignInTransitions.allowed.keys)
    }

    @ParameterizedTest(name = "{0} -> {1} is allowed")
    @MethodSource("allowedPairs")
    fun `each allowed transition is accepted`(from: SignInStep, to: SignInStep) {
        val machine = machineAt(from)
        val move = machine.offer(stateFor(to))
        assertIs<SignInMove.Accepted>(move, "$from -> $to")
        assertEquals(to, machine.state.step)
    }

    @ParameterizedTest(name = "{0} -> {1} is refused")
    @MethodSource("refusedPairs")
    fun `each transition not in the table is refused and changes nothing`(from: SignInStep, to: SignInStep) {
        val machine = machineAt(from)
        assertEquals(SignInMove.Rejected(from, to), machine.offer(stateFor(to)))
        assertEquals(from, machine.state.step)
    }

    @Test
    fun `closed is terminal and stops have no way forward but back or out`() {
        assertTrue(SignInTransitions.allowed.getValue(SignInStep.CLOSED).isEmpty())
        for (stop in listOf(SignInStep.REGISTRATION_REQUIRED, SignInStep.PREMIUM_REQUIRED)) {
            assertFalse(SignInTransitions.isAllowed(stop, SignInStep.READY))
            assertFalse(SignInTransitions.isAllowed(stop, SignInStep.WAIT_CODE))
        }
        assertFalse(SignInTransitions.isAllowed(SignInStep.READY, SignInStep.WAIT_PHONE_NUMBER))
    }

    @Test
    fun `a normal sign-in reaches ready`() {
        val m = SignInMachine()
        listOf(
            SignInState.WaitPhoneNumber,
            SignInState.WaitCode("authenticationCodeTypeTelegramMessage", 0),
            SignInState.WaitPassword("hint"),
        )
            .forEach { assertIs<SignInMove.Accepted>(m.offer(it)) }
        val ready = assertIs<SignInMove.Accepted>(m.offer(SignInState.Ready))
        assertEquals(AccountAuthStatus.READY, ready.status)
    }

    @Test
    fun `registration and premium stop the sign-in`() {
        val reg = machineAt(SignInStep.WAIT_CODE)
        assertEquals(AccountAuthStatus.STOPPED, (reg.offer(SignInState.RegistrationRequired) as SignInMove.Accepted).status)
        val premium = machineAt(SignInStep.WAIT_PHONE_NUMBER)
        assertEquals(AccountAuthStatus.STOPPED, (premium.offer(SignInState.PremiumRequired) as SignInMove.Accepted).status)
        // Closing the client after a stop keeps the stop visible.
        reg.offer(SignInState.Closing)
        assertEquals(AccountAuthStatus.STOPPED, reg.offer(SignInState.Closed).let { (it as SignInMove.Accepted).status })
    }

    @Test
    fun `a session ended elsewhere is told apart from the owner's sign-out`() {
        val elsewhere = machineAt(SignInStep.READY)
        listOf(SignInState.LoggingOut, SignInState.Closing, SignInState.Closed).forEach {
            assertEquals(AccountAuthStatus.SIGNED_OUT_ELSEWHERE, (elsewhere.offer(it) as SignInMove.Accepted).status)
        }

        val owner = machineAt(SignInStep.READY)
        owner.markLogOutRequested()
        listOf(SignInState.LoggingOut, SignInState.Closing, SignInState.Closed).forEach {
            assertEquals(AccountAuthStatus.SIGNED_OUT, (owner.offer(it) as SignInMove.Accepted).status)
        }
    }

    @Test
    fun `a client we close ourselves does not make a signed-in account look signed out`() {
        val machine = machineAt(SignInStep.READY)
        machine.markCloseRequested()
        listOf(SignInState.Closing, SignInState.Closed).forEach {
            assertEquals(AccountAuthStatus.READY, (machine.offer(it) as SignInMove.Accepted).status)
        }
        // An owner's logout still wins over a close.
        val owner = machineAt(SignInStep.READY)
        owner.markCloseRequested()
        owner.markLogOutRequested()
        assertEquals(AccountAuthStatus.SIGNED_OUT, (owner.offer(SignInState.LoggingOut) as SignInMove.Accepted).status)
    }

    @Test
    fun `dev builds always use the test DC`() {
        assertTrue(TelegramEnvironment.useTestDc(BuildProfile.DEV, wantsTestDc = false))
        assertTrue(TelegramEnvironment.useTestDc(BuildProfile.DEV, wantsTestDc = true))
        assertFalse(TelegramEnvironment.useTestDc(BuildProfile.RELEASE, wantsTestDc = false))
        assertTrue(TelegramEnvironment.useTestDc(BuildProfile.RELEASE, wantsTestDc = true))
    }

    companion object {
        @JvmStatic
        fun allowedPairs(): List<Arguments> = SignInTransitions.allowed.flatMap { (from, tos) -> tos.map { Arguments.of(from, it) } }

        @JvmStatic
        fun refusedPairs(): List<Arguments> = SignInStep.entries.flatMap { from ->
            SignInStep.entries.filter { to -> to != from && to !in SignInTransitions.allowed.getValue(from) }.map { Arguments.of(from, it) }
        }

        fun stateFor(step: SignInStep): SignInState = when (step) {
            SignInStep.STARTING -> SignInState.Starting
            SignInStep.WAIT_PHONE_NUMBER -> SignInState.WaitPhoneNumber
            SignInStep.WAIT_CODE -> SignInState.WaitCode("authenticationCodeTypeSms", 60)
            SignInStep.WAIT_PASSWORD -> SignInState.WaitPassword("")
            SignInStep.WAIT_EMAIL_ADDRESS -> SignInState.WaitEmailAddress
            SignInStep.WAIT_EMAIL_CODE -> SignInState.WaitEmailCode("a***@example.com")
            SignInStep.WAIT_OTHER_DEVICE -> SignInState.WaitOtherDevice("tg://login?token=example")
            SignInStep.REGISTRATION_REQUIRED -> SignInState.RegistrationRequired
            SignInStep.PREMIUM_REQUIRED -> SignInState.PremiumRequired
            SignInStep.READY -> SignInState.Ready
            SignInStep.LOGGING_OUT -> SignInState.LoggingOut
            SignInStep.CLOSING -> SignInState.Closing
            SignInStep.CLOSED -> SignInState.Closed
        }

        /** A machine walked to [step] along allowed transitions only. */
        fun machineAt(step: SignInStep): SignInMachine {
            val path = pathTo(step)
            return SignInMachine().also { m -> path.forEach { s -> check(m.offer(stateFor(s)) is SignInMove.Accepted) } }
        }

        private fun pathTo(target: SignInStep): List<SignInStep> {
            val previous = mutableMapOf<SignInStep, SignInStep>()
            val queue = ArrayDeque(listOf(SignInStep.STARTING))
            val seen = mutableSetOf(SignInStep.STARTING)
            while (queue.isNotEmpty()) {
                val s = queue.removeFirst()
                for (n in SignInTransitions.allowed.getValue(s)) {
                    if (seen.add(n)) {
                        previous[n] = s
                        queue += n
                    }
                }
            }
            val path = generateSequence(target) { previous[it] }.toList().reversed()
            return path.drop(1)
        }
    }
}
