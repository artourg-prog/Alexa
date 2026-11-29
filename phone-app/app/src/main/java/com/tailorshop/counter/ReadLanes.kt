package com.tailorshop.counter

import java.util.concurrent.Executors

/** A foreground Find never queues behind automatic history/configuration reads. Both lanes stay bounded and serial. */
class ReadLanes {
    val background = Executors.newSingleThreadExecutor()
    val lookup = Executors.newSingleThreadExecutor()
    fun shutdown() { background.shutdown(); lookup.shutdown() }
}
