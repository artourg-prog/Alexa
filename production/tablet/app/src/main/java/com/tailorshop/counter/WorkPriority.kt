package com.tailorshop.counter

import java.util.concurrent.atomic.AtomicBoolean

/**
 * A waiting person's work takes the next network turn; requests already in flight finish normally.
 *  - [request]: newly SAVED work. Always latched; ordinary work yields to it at its next request boundary.
 *  - [poll]: a screen asking again about an entry it waits on (every 2 s). Coalesced: it is latched only when that
 *    entry has had no priority turn for [pollGapMs], so repeated polls can't keep ordinary work and pickups stopped.
 *  - [drain]: runs passes under the shared gate and, after releasing it, takes work that arrived at the end of a pass.
 */
class WorkPriority(private val now: () -> Long = { System.nanoTime() / 1_000_000 }, val pollGapMs: Long = POLL_GAP_MS) {
    private val pending = linkedSetOf<String>()
    private var active: String? = null
    private val lastTurn = HashMap<String, Long>()

    @Synchronized fun request(id: String) { if (id.isNotBlank() && id != active) pending.add(id) }

    /** A repeated confirmation poll: latched only if [id] hasn't had a priority turn within [pollGapMs]. */
    @Synchronized fun poll(id: String) {
        if (id.isBlank() || id == active || id in pending) return
        val last = lastTurn[id]
        if (last != null && now() - last < pollGapMs) return
        pending.add(id)
    }

    @Synchronized fun waiting() = pending.isNotEmpty()
    @Synchronized private fun take(): String? = pending.firstOrNull()?.also { pending.remove(it); active = it }
    @Synchronized private fun finished(id: String) {
        if (active == id) active = null
        val t = now()
        lastTurn[id] = t
        lastTurn.entries.removeAll { it.key != id && t - it.value >= pollGapMs } // bounded: only recent turns matter
    }

    /** One ordinary pass, yielding between safe requests whenever newer foreground work arrives. */
    fun run(finish: (String?, () -> Boolean) -> Unit, pickup: (() -> Boolean) -> Unit) {
        fun priority() {
            repeat(8) {
                val id = take() ?: return
                // Finish this person's bounded pass before taking the next foreground event.
                // A second waiting person must not make us discard the first priority turn.
                try { finish(id) { false } } finally { finished(id) }
            }
        }
        priority()
        if (!waiting()) finish(null, ::waiting)
        priority()
        if (!waiting()) pickup(::waiting)
        priority()
    }

    /**
     * Runs [pass] while holding [gate]; returns false when another caller already holds it (that holder then takes
     * what was latched). After each pass the gate is released FIRST and [waiting] checked SECOND, and every caller
     * latches BEFORE trying the gate: so a request that arrives after a pass's last priority point is either seen
     * here, or its own caller finds the gate free. At most [maxPasses] passes, so a stream of saves can't hold one
     * caller here forever (QueueJob / the 5 s tick pick up anything left).
     */
    fun drain(gate: AtomicBoolean, maxPasses: Int = 4, pass: () -> Unit): Boolean {
        var ran = false
        repeat(maxPasses) {
            if (!gate.compareAndSet(false, true)) return ran
            ran = true
            try { pass() } finally { gate.set(false) }
            if (!waiting()) return ran
        }
        return ran
    }

    companion object {
        const val POLL_GAP_MS = 10_000L
    }
}
