package com.tailorshop.counter

/** A waiting person's work takes the next network turn; requests already in flight finish normally. */
class WorkPriority {
    private val pending = linkedSetOf<String>()
    private var active: String? = null

    @Synchronized fun request(id: String) { if (id.isNotBlank() && id != active) pending.add(id) }
    @Synchronized fun waiting() = pending.isNotEmpty()
    @Synchronized private fun take(): String? = pending.firstOrNull()?.also { pending.remove(it); active = it }
    @Synchronized private fun finished(id: String) { if (active == id) active = null }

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
}
