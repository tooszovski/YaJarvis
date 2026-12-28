package local.yajarvis.command

import java.time.ZonedDateTime

/**
 * The wall clock of the device with its current zone. Android: `WallClock { ZonedDateTime.now() }`.
 * Read only to show the time; never used for a timer deadline, because the owner or the network can change it.
 */
fun interface WallClock {
    fun now(): ZonedDateTime
}

/**
 * Milliseconds from an arbitrary origin. The value never decreases and does not follow wall clock changes.
 * Android: `MonotonicClock { SystemClock.elapsedRealtime() }`. Only differences of two reads have a meaning.
 */
fun interface MonotonicClock {
    fun millis(): Long
}
