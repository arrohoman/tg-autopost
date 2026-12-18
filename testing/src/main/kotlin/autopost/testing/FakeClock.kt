package autopost.testing

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock tests move by hand. Always UTC. */
class FakeClock(private var now: Instant = Instant.parse("2026-12-18T10:00:00Z")) : Clock() {
    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    fun advance(by: Duration) {
        now = now.plus(by)
    }

    fun set(instant: Instant) {
        now = instant
    }
}
