package autopost.core.data

import autopost.core.data.db.AutopostDatabase
import autopost.core.domain.PinProblem
import autopost.core.domain.PinRules
import autopost.core.secrets.PinHash
import autopost.core.secrets.PinHasher
import java.time.Clock
import java.time.Instant

sealed interface UnlockResult {
    data object Unlocked : UnlockResult

    data object NoPinSet : UnlockResult

    data class WrongPin(val triesBeforeWait: Int) : UnlockResult

    data class MustWait(val until: Instant) : UnlockResult
}

sealed interface SetPinResult {
    data object Done : SetPinResult

    data class Refused(val problem: PinProblem) : SetPinResult

    /** Changing a PIN needs the current one. */
    data class CurrentPinWrong(val unlock: UnlockResult) : SetPinResult
}

/**
 * The app PIN lock. Wrong tries are counted in the database, so restarting the app does not reset
 * the wait. Only a salted PBKDF2 hash of the PIN is stored.
 */
class PinLock(
    private val db: AutopostDatabase,
    private val clock: Clock,
    private val audit: AuditLog,
    private val iterations: Int = PinHasher.ITERATIONS,
) {
    fun isPinSet(): Boolean = DbLock.run { db.appLockQueries.get().executeAsOneOrNull() != null }

    fun unlock(pin: CharArray): UnlockResult = DbLock.run {
        val row = db.appLockQueries.get().executeAsOneOrNull() ?: return UnlockResult.NoPinSet
        val now = clock.instant()
        val lastFailure = row.last_failure_at_ms?.let(Instant::ofEpochMilli)
        val waitUntil = lastFailure?.let { PinRules.lockedUntil(row.failed_attempts.toInt(), it) }
        if (waitUntil != null && now < waitUntil) return UnlockResult.MustWait(waitUntil)

        return if (PinHasher.verify(pin, PinHash(row.pin_salt, row.pin_hash, row.pin_iterations.toInt()))) {
            db.transaction {
                db.appLockQueries.resetFailures(now.toEpochMilli())
                audit.append(LOCAL_USER, "app.unlocked", "app")
            }
            UnlockResult.Unlocked
        } else {
            val failures = row.failed_attempts.toInt() + 1
            db.transaction {
                db.appLockQueries.recordFailure(now.toEpochMilli(), now.toEpochMilli())
                audit.append(LOCAL_USER, "app.unlock_failed", "app", "wrong PIN, try $failures")
            }
            PinRules.lockedUntil(failures, now)?.let { UnlockResult.MustWait(it) }
                ?: UnlockResult.WrongPin(PinRules.FREE_ATTEMPTS - failures)
        }
    }

    fun setPin(newPin: CharArray, currentPin: CharArray?): SetPinResult = DbLock.run {
        PinRules.validate(String(newPin))?.let { return SetPinResult.Refused(it) }
        if (isPinSet()) {
            val check = currentPin?.let { unlock(it) } ?: UnlockResult.WrongPin(PinRules.FREE_ATTEMPTS)
            if (check != UnlockResult.Unlocked) return SetPinResult.CurrentPinWrong(check)
        }
        val hash = PinHasher.hash(newPin, iterations)
        db.transaction {
            db.appLockQueries.setPin(hash.hash, hash.salt, hash.iterations.toLong(), clock.instant().toEpochMilli())
            audit.append(LOCAL_USER, "app.pin_set", "app")
        }
        return SetPinResult.Done
    }

    private companion object {
        // The app PIN holder is the owner (Sprint 8); team members unlock with their own PIN in TeamRepository.
        const val LOCAL_USER = "owner"
    }
}
