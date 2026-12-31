package com.tailorshop.counter

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * 137 (remote-support-v1): when a pushed update may install. Two minutes without a touch, nothing unsaved, nothing being sent, and never
 * 7:58–8:15 PM shop time (the evening print and the automatic save). With Sofia off the screen only sending and the evening hold it.
 * The person's own "Check for update" doesn't come here. Every check of the file itself stays in [Updater].
 */
object QuietInstall {
    enum class Wait { EVENING, SENDING, VOICE, UNSAVED, TOUCH }
    const val IDLE_MS = 120_000L
    const val AGAIN_MS = 3600_000L                             // the same version isn't tried again by itself for an hour
    private val FROM = LocalTime.of(19, 58); private val TO = LocalTime.of(20, 15)
    private val SHOP: ZoneId = ZoneId.of("America/Los_Angeles")

    fun evening(ms: Long): Boolean = Instant.ofEpochMilli(ms).atZone(SHOP).toLocalTime().let { it >= FROM && it < TO }

    /** What it waits for, or null = now. */
    fun wait(onScreen: Boolean, idleMs: Long, unsaved: Boolean, sending: Boolean, voice: Boolean, nowMs: Long): Wait? = when {
        evening(nowMs) -> Wait.EVENING
        sending -> Wait.SENDING
        !onScreen -> null
        voice -> Wait.VOICE
        unsaved -> Wait.UNSAVED
        idleMs < IDLE_MS -> Wait.TOUCH
        else -> null
    }

    /** One look again, when it can have changed: no steady asking. */
    fun againIn(w: Wait, idleMs: Long, nowMs: Long): Long = when (w) {
        Wait.EVENING -> Instant.ofEpochMilli(nowMs).atZone(SHOP).let { t -> java.time.Duration.between(t, t.toLocalDate().atTime(TO).atZone(SHOP)).toMillis().coerceAtLeast(1_000) + 1_000 }
        Wait.SENDING -> 10_000
        Wait.TOUCH -> (IDLE_MS - idleMs).coerceIn(1_000, IDLE_MS) + 500
        Wait.VOICE, Wait.UNSAVED -> IDLE_MS
    }

    /** The try ended before the install began, though a build is there or the shop didn't answer: tried again, at most [Ask.TRIES] times. */
    fun cutOff(began: Boolean, answered: Boolean, build: Boolean, tries: Int): Boolean = !began && (!answered || build) && tries < Ask.TRIES

    /** An urgent build found by a look (not by its own push): not the same version again within the hour. */
    fun mayTry(code: Long, triedCode: Long, triedMs: Long, nowMs: Long): Boolean = code != triedCode || nowMs - triedMs !in 0 until AGAIN_MS
}
