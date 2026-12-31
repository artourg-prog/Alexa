package com.tailorshop.counter

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * 137 (PR #38 8239977402, 8238394249): remote support's questions that still wait for an answer. An "updates" push writes one down and plans
 * its job at once: left within seconds of the push, Android puts Sofia to sleep before she has asked, and the job then asks for her. It ends
 * when the database answered, or after [TRIES] runs; after that the one look a night asks. Kept on the device, so a stopped app loses nothing.
 */
data class Ask(val kind: Int = NONE, val at: Long = 0, val tries: Int = 0) {
    val open get() = kind != NONE
    val pushed get() = kind == PUSH
    /** A push, and the one look a night (Art 8245259037: updates by themselves), install any newer build, one try each; opening Sofia only one
     *  marked "install now". Always in a quiet moment ([QuietInstall]) and with every check of [Updater]. */
    fun takesAny(triedMs: Long) = open && !triedSince(at, triedMs)

    /** After one look that began when this said [seen]. A push that came meanwhile stays open: its question wasn't asked yet. */
    fun after(seen: Ask, answered: Boolean, byJob: Boolean): Ask = when {
        kind != seen.kind || at != seen.at -> this
        answered || !open -> Ask()
        byJob && tries + 1 >= TRIES -> Ask()
        byJob -> copy(tries = tries + 1)
        else -> this
    }

    companion object {
        const val NONE = 0; const val NIGHT = 1; const val PUSH = 2
        const val TRIES = 5
        /** The job waits this long: with Sofia open she has asked by herself by then, and the job is taken back. */
        const val JOB_AFTER_MS = 10_000L
        private val NIGHT_AT = LocalTime.of(21, 0)
        private val FROM = LocalTime.of(19, 55); private val TO = LocalTime.of(20, 15)   // the evening print and save
        private val SHOP: ZoneId = ZoneId.of("America/Los_Angeles")

        /** One install try for one push, whichever of the two ways sees it first. */
        fun triedSince(pushMs: Long, triedMs: Long) = pushMs > 0 && triedMs >= pushMs
        /** Until the next 9 PM shop time. */
        fun nightIn(nowMs: Long): Long { val t = Instant.ofEpochMilli(nowMs).atZone(SHOP); val today = t.toLocalDate().atTime(NIGHT_AT).atZone(SHOP)
            return Duration.between(t, if (t.isBefore(today)) today else t.toLocalDate().plusDays(1).atTime(NIGHT_AT).atZone(SHOP)).toMillis() }
        /** A night look Android ran late, into the next evening's print: 0 = go on, otherwise how long to wait. */
        fun eveningIn(nowMs: Long): Long { val t = Instant.ofEpochMilli(nowMs).atZone(SHOP); val c = t.toLocalTime()
            return if (c < FROM || c >= TO) 0 else Duration.between(t, t.toLocalDate().atTime(TO).atZone(SHOP)).toMillis() + 1_000 }
    }
}
