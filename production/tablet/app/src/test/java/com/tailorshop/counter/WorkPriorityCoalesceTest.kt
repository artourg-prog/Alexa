package com.tailorshop.counter

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

// Review of 1eedd50 (Alexa#4), findings 1-3: a screen's repeated 2 s confirmation poll must not keep ordinary work and
// pickups stopped; QueueJob must not reschedule itself at 0 while a foreground pass holds the gate; a request arriving
// at the end of a pass must not be stranded until the next timer.
class WorkPriorityCoalesceTest {
    private var clock = 0L
    private val q = WorkPriority(now = { clock })

    /** Ordinary work: [n] requests of 1 s each; the waiting screen polls [polled] during every one of them. */
    private class Load(n: Int) { val history = ArrayDeque((1..n).map { "h$it" }); val pickups = ArrayDeque((1..n).map { "p$it" }) }

    private fun pass(load: Load, turns: MutableList<Pair<String, Long>>, polled: String, poll: (String) -> Unit) = q.run({ id, yield ->
        if (id != null) { clock += 1_000; turns += id to clock; return@run }
        while (load.history.isNotEmpty()) { if (yield()) break; load.history.removeFirst(); clock += 1_000; poll(polled) }
    }, { yield ->
        while (load.pickups.isNotEmpty()) { if (yield()) break; load.pickups.removeFirst(); clock += 1_000; poll(polled) }
    })

    @Test fun sustainedPollingKeepsOrdinaryWorkAndPickupsMovingAndStillGivesTheScreenATurnEveryGap() {
        val load = Load(20); val turns = mutableListOf<Pair<String, Long>>()
        q.request("A")                                                           // newly saved: first turn at once
        var passes = 0
        while ((load.history.isNotEmpty() || load.pickups.isNotEmpty()) && passes < 10) { pass(load, turns, "A", q::poll); passes++; clock += 5_000 }
        assertTrue("all 40 ordinary requests done in $passes passes", load.history.isEmpty() && load.pickups.isEmpty())
        assertTrue("passes=$passes", passes <= 3)                                // 1eedd50: one of each per pass (40 passes)
        assertEquals("A", turns.first().first); assertEquals(1_000L, turns.first().second)
        val gaps = turns.zipWithNext { a, b -> b.second - a.second }
        assertTrue("polls coalesced: $gaps", gaps.all { it >= q.pollGapMs })      // never more than one turn per gap...
        assertTrue("screen still served: $gaps", gaps.all { it <= q.pollGapMs + 2_000 + 5_000 }) // ...and never starved
    }

    @Test fun uncoalescedRequestsWouldStopOrdinaryWorkEveryRequest() {           // the 1eedd50 behaviour, for contrast
        val load = Load(20); val turns = mutableListOf<Pair<String, Long>>()
        q.request("A"); pass(load, turns, "A", q::request)
        assertEquals(19, load.history.size); assertEquals(19, load.pickups.size)
    }

    @Test fun newlySavedWorkStillPreemptsOrdinaryWorkAtTheNextRequestBoundary() {
        val load = Load(5); val order = mutableListOf<String>()
        q.run({ id, yield ->
            if (id != null) { order += id; return@run }
            while (load.history.isNotEmpty()) { if (yield()) break; order += load.history.removeFirst(); if (order.size == 2) q.request("SAVED") }
        }, { yield -> while (load.pickups.isNotEmpty()) { if (yield()) break; order += load.pickups.removeFirst() } })
        assertEquals(listOf("h1", "h2", "SAVED", "p1", "p2", "p3", "p4", "p5"), order)
    }

    @Test fun aPollForAnEntryWithNoRecentTurnIsLatchedAndDuplicatesAreIgnored() {
        q.poll("B"); assertTrue(q.waiting())                                    // e.g. an entry saved before a restart
        q.poll("B"); q.run({ id, _ -> if (id == "B") { q.poll("B"); q.request("B") } }, {})
        assertFalse(q.waiting())                                                // active / pending: not latched twice
        clock += q.pollGapMs - 1; q.poll("B"); assertFalse(q.waiting())
        clock += 1; q.poll("B"); assertTrue(q.waiting())
        q.poll(""); q.request("")                                               // blank ids never latched
    }

    @Test fun aBusyGateRunsNothingTheHolderTakesTheLatchedWorkAndTheJobDoesNotSpin() {
        val gate = AtomicBoolean(false); val served = mutableListOf<String>(); var background: Boolean? = null
        val foreground = q.drain(gate) {
            q.run({ id, _ -> id?.let { served += it } }, {
                q.request("NEW")                                                // saved while the foreground pass runs
                background = q.drain(gate) { fail("must not run while the gate is held") } // QueueJob fires now
            })
        }
        assertTrue(foreground); assertEquals(false, background)
        assertEquals(listOf("NEW"), served)                                     // taken by the holder, no timer needed
        assertEquals(60_000L, QueueJob.retryDelay(ran = false, waiting = true)) // skipped job: normal delay, no spin
        assertEquals(0L, QueueJob.retryDelay(ran = true, waiting = true))
        assertEquals(60_000L, QueueJob.retryDelay(ran = true, waiting = false))
        assertFalse(gate.get())
    }

    @Test fun aRequestArrivingAfterThePassesLastPriorityPointIsNotStranded() {
        val gate = AtomicBoolean(false); val served = mutableListOf<String>(); var passes = 0
        assertTrue(q.drain(gate) {
            passes++
            q.run({ id, _ -> id?.let { served += it } }, {})
            if (passes == 1) q.request("LATE")                                  // after the final priority(), gate still held
        })
        assertEquals(2, passes); assertEquals(listOf("LATE"), served); assertFalse(q.waiting())
        // The other order: it arrives just after the holder released the gate and found nothing waiting.
        q.request("AFTER"); assertTrue(q.drain(gate) { q.run({ id, _ -> id?.let { served += it } }, {}) })
        assertEquals(listOf("LATE", "AFTER"), served)
    }

    @Test fun aStreamOfSavesCannotHoldOneCallerForever() {
        val gate = AtomicBoolean(false); var passes = 0
        q.drain(gate, maxPasses = 4) { passes++; q.run({ _, _ -> }, {}); q.request("S$passes") }
        assertEquals(4, passes); assertTrue(q.waiting()); assertFalse(gate.get()) // left for the next tick / job at 0
    }

    @Test fun aFailingPassReleasesTheGate() {
        val gate = AtomicBoolean(false)
        runCatching { q.drain(gate) { throw IllegalStateException("offline") } }
        assertFalse(gate.get())
    }
}
