package autopost.core.domain

import autopost.core.domain.kit.StateMachine

/** Where an account's Telegram sign-in stands, as TDLib reports it (authorizationState*). */
enum class SignInStep {
    STARTING,
    WAIT_PHONE_NUMBER,
    WAIT_CODE,
    WAIT_PASSWORD,
    WAIT_EMAIL_ADDRESS,
    WAIT_EMAIL_CODE,
    WAIT_OTHER_DEVICE,

    /** The number has no Telegram account. The app never creates one (guardrail 9): stop. */
    REGISTRATION_REQUIRED,

    /** Telegram wants a Premium purchase before sign-in. The app never buys anything: stop. */
    PREMIUM_REQUIRED,
    READY,
    LOGGING_OUT,
    CLOSING,
    CLOSED,
}

/** A sign-in step with what the screen needs to show for it. */
sealed interface SignInState {
    val step: SignInStep

    data object Starting : SignInState {
        override val step = SignInStep.STARTING
    }

    data object WaitPhoneNumber : SignInState {
        override val step = SignInStep.WAIT_PHONE_NUMBER
    }

    /** [codeType] is TDLib's type name, such as authenticationCodeTypeTelegramMessage. */
    data class WaitCode(val codeType: String, val timeoutSeconds: Int) : SignInState {
        override val step = SignInStep.WAIT_CODE
    }

    data class WaitPassword(val hint: String) : SignInState {
        override val step = SignInStep.WAIT_PASSWORD
    }

    data object WaitEmailAddress : SignInState {
        override val step = SignInStep.WAIT_EMAIL_ADDRESS
    }

    data class WaitEmailCode(val emailPattern: String) : SignInState {
        override val step = SignInStep.WAIT_EMAIL_CODE
    }

    /** Confirm on a device that is already signed in, by opening [link] (shown as a QR code). */
    data class WaitOtherDevice(val link: String) : SignInState {
        override val step = SignInStep.WAIT_OTHER_DEVICE
    }

    data object RegistrationRequired : SignInState {
        override val step = SignInStep.REGISTRATION_REQUIRED
    }

    data object PremiumRequired : SignInState {
        override val step = SignInStep.PREMIUM_REQUIRED
    }

    data object Ready : SignInState {
        override val step = SignInStep.READY
    }

    data object LoggingOut : SignInState {
        override val step = SignInStep.LOGGING_OUT
    }

    data object Closing : SignInState {
        override val step = SignInStep.CLOSING
    }

    data object Closed : SignInState {
        override val step = SignInStep.CLOSED
    }
}

/**
 * The sign-in state machine (CLAUDE.md: every state machine is a table). TDLib drives the steps; the
 * app accepts only the moves listed here, and treats anything else as a fault to hold and report.
 */
object SignInTransitions {
    private val waitingForPerson = setOf(
        SignInStep.WAIT_PHONE_NUMBER,
        SignInStep.WAIT_CODE,
        SignInStep.WAIT_PASSWORD,
        SignInStep.WAIT_EMAIL_ADDRESS,
        SignInStep.WAIT_EMAIL_CODE,
        SignInStep.WAIT_OTHER_DEVICE,
    )
    private val shutdownSteps = setOf(SignInStep.LOGGING_OUT, SignInStep.CLOSING)

    val machine: StateMachine<SignInStep> = StateMachine.table(SignInStep.entries) {
        allow(SignInStep.STARTING, SignInStep.WAIT_PHONE_NUMBER, because = "a new session asks for the phone number")
        allow(SignInStep.STARTING, SignInStep.READY, because = "a saved session goes straight to ready")
        allow(
            SignInStep.WAIT_PHONE_NUMBER,
            SignInStep.WAIT_CODE,
            SignInStep.WAIT_OTHER_DEVICE,
            SignInStep.WAIT_EMAIL_ADDRESS,
            because = "Telegram asks for the next proof after the phone number",
        )
        allow(SignInStep.WAIT_PHONE_NUMBER, SignInStep.PREMIUM_REQUIRED, because = "Telegram wants Premium for this sign-in: a stop")
        allow(SignInStep.WAIT_CODE, SignInStep.WAIT_PASSWORD, SignInStep.WAIT_EMAIL_ADDRESS, because = "Telegram asks for a further proof")
        allow(SignInStep.WAIT_CODE, SignInStep.REGISTRATION_REQUIRED, because = "no account for this number: a stop (guardrail 9)")
        allow(SignInStep.WAIT_CODE, SignInStep.READY, because = "the code was right")
        allow(SignInStep.WAIT_CODE, SignInStep.WAIT_PHONE_NUMBER, because = "the person starts again")
        allow(SignInStep.WAIT_EMAIL_ADDRESS, SignInStep.WAIT_EMAIL_CODE, because = "an email code was sent")
        allow(SignInStep.WAIT_EMAIL_ADDRESS, SignInStep.WAIT_PHONE_NUMBER, because = "the person starts again")
        allow(SignInStep.WAIT_EMAIL_CODE, SignInStep.WAIT_CODE, SignInStep.WAIT_PASSWORD, because = "Telegram asks for a further proof")
        allow(SignInStep.WAIT_EMAIL_CODE, SignInStep.REGISTRATION_REQUIRED, because = "no account for this number: a stop (guardrail 9)")
        allow(SignInStep.WAIT_EMAIL_CODE, SignInStep.READY, because = "the email code was right")
        allow(SignInStep.WAIT_EMAIL_CODE, SignInStep.WAIT_PHONE_NUMBER, because = "the person starts again")
        allow(SignInStep.WAIT_OTHER_DEVICE, SignInStep.WAIT_PASSWORD, because = "the other device confirmed; a password follows")
        allow(SignInStep.WAIT_OTHER_DEVICE, SignInStep.REGISTRATION_REQUIRED, because = "no account for this number: a stop (guardrail 9)")
        allow(SignInStep.WAIT_OTHER_DEVICE, SignInStep.READY, because = "the other device confirmed")
        allow(SignInStep.WAIT_OTHER_DEVICE, SignInStep.WAIT_PHONE_NUMBER, because = "the person starts again")
        allow(SignInStep.WAIT_PASSWORD, SignInStep.READY, because = "the password was right")
        allow(SignInStep.WAIT_PASSWORD, SignInStep.WAIT_PHONE_NUMBER, because = "the person starts again")
        // Stops: the only way on is back to the phone number, or shutting the client down.
        allow(SignInStep.REGISTRATION_REQUIRED, SignInStep.WAIT_PHONE_NUMBER, because = "the person tries another number")
        allow(SignInStep.PREMIUM_REQUIRED, SignInStep.WAIT_PHONE_NUMBER, because = "the person tries another number")
        SignInStep.entries.filter { it !in shutdownSteps && it != SignInStep.CLOSED }.forEach {
            allow(it, shutdownSteps, because = "the person signs out, or the app closes the client")
        }
        allow(SignInStep.LOGGING_OUT, SignInStep.CLOSING, because = "the sign-out finished; the client closes")
        allow(SignInStep.CLOSING, SignInStep.CLOSED, because = "the client is closed")
        // CLOSED is final: a closed client is never reused. Signing in again starts a new client.
    }

    val allowed: Map<SignInStep, Set<SignInStep>> = machine.allowed

    fun isAllowed(from: SignInStep, to: SignInStep): Boolean = machine.canMoveOrStay(from, to)

    fun isWaitingForPerson(step: SignInStep): Boolean = step in waitingForPerson

    fun isStop(step: SignInStep): Boolean = step == SignInStep.REGISTRATION_REQUIRED || step == SignInStep.PREMIUM_REQUIRED
}

/** What an account's sign-in means for the rest of the app. */
enum class AccountAuthStatus {
    SIGNING_IN,
    READY,

    /** The number has no Telegram account, or needs Premium to sign in: the person must act elsewhere. */
    STOPPED,

    /** The owner signed it out. */
    SIGNED_OUT,

    /** The session was ended from another device or by Telegram: the account is paused until "Sign in again". */
    SIGNED_OUT_ELSEWHERE,
}

/** Result of offering a new TDLib state to [SignInMachine]. */
sealed interface SignInMove {
    data class Accepted(val from: SignInStep, val to: SignInState, val status: AccountAuthStatus) : SignInMove

    /** Not in [SignInTransitions]. The state is unchanged; the caller holds and alerts. */
    data class Rejected(val from: SignInStep, val to: SignInStep) : SignInMove
}

/** Tracks one account's sign-in through [SignInTransitions]. Not thread-safe: one owner per account. */
class SignInMachine {
    var state: SignInState = SignInState.Starting
        private set
    var status: AccountAuthStatus = AccountAuthStatus.SIGNING_IN
        private set
    private var wasReady = false

    @Volatile private var logOutRequested = false

    @Volatile private var closeRequested = false

    /** Call before asking TDLib to log out, so the logout is not taken for one from elsewhere. */
    fun markLogOutRequested() {
        logOutRequested = true
    }

    /**
     * Call before closing the client ourselves. A session we closed is not a session ended elsewhere: the account is
     * still authorized on Telegram, so its status must not change (the app only says "signed out" for what it knows).
     */
    fun markCloseRequested() {
        closeRequested = true
    }

    fun offer(next: SignInState): SignInMove {
        val from = state.step
        if (!SignInTransitions.isAllowed(from, next.step)) return SignInMove.Rejected(from, next.step)
        state = next
        if (next.step == SignInStep.READY) wasReady = true
        status = statusFor(next.step)
        return SignInMove.Accepted(from, next, status)
    }

    private fun statusFor(step: SignInStep): AccountAuthStatus = when {
        step == SignInStep.READY -> AccountAuthStatus.READY
        SignInTransitions.isStop(step) -> AccountAuthStatus.STOPPED
        step in setOf(SignInStep.LOGGING_OUT, SignInStep.CLOSING, SignInStep.CLOSED) -> when {
            logOutRequested -> AccountAuthStatus.SIGNED_OUT
            // Closed by us, not ended: nothing is known to have changed on Telegram's side.
            closeRequested -> status
            // Ending a session that was signed in, without the owner asking, means another device
            // or Telegram ended it.
            wasReady || status == AccountAuthStatus.SIGNED_OUT_ELSEWHERE -> AccountAuthStatus.SIGNED_OUT_ELSEWHERE
            status == AccountAuthStatus.STOPPED -> AccountAuthStatus.STOPPED
            else -> AccountAuthStatus.SIGNED_OUT
        }
        else -> AccountAuthStatus.SIGNING_IN
    }
}

/** Which Telegram environment a client may use (guardrails 9 and 12). */
object TelegramEnvironment {
    /** Dev builds always use the test DC. A release build uses production unless asked for the test DC. */
    fun useTestDc(profile: BuildProfile, wantsTestDc: Boolean): Boolean = profile == BuildProfile.DEV || wantsTestDc
}
