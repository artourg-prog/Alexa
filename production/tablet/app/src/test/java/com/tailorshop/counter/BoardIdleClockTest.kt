package com.tailorshop.counter

import org.junit.Assert.assertEquals
import org.junit.Test

class BoardIdleClockTest {
    @Test fun latestInteractionStartsAFullMinute() {
        var now = 0L
        val clock = BoardIdleClock { now }
        now = 59_999L
        assertEquals(1L, clock.remaining())
        clock.touch()
        now += 59_999L
        assertEquals(1L, clock.remaining())
        now += 1L
        assertEquals(0L, clock.remaining())
        now += 600_000L
        assertEquals(0L, clock.remaining())
    }
}
