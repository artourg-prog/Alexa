package com.tailorshop.counter

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SofiaTraceTest {
    @Test fun disabledJournalPreservesSuccessWithoutAndroidClock() {
        assertEquals(42, SofiaTrace.work("sofia_lookup") { 42 })
    }
    @Test fun disabledJournalPreservesExactFailure() {
        val expected = IllegalStateException("private detail is not recorded")
        try { SofiaTrace.work("sofia_lookup") { throw expected }; fail("must throw") }
        catch (actual: IllegalStateException) { assertSame(expected, actual) }
    }
    @Test fun serverReplyIsNotChangedByObservation() {
        val reply = JSONObject().put("result", "DENIED")
        assertSame(reply, SofiaTrace.post("sofia_pickup_server", JSONObject().put("mode", "pickupRequest")) { reply })
    }
}
