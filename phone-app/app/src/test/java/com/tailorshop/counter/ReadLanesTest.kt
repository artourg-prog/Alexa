package com.tailorshop.counter

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ReadLanesTest {
    @Test fun foregroundFindRunsWhileBackgroundReadIsStalled() {
        val lanes = ReadLanes()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val found = CountDownLatch(1)
        try {
            lanes.background.execute { started.countDown(); release.await(5, TimeUnit.SECONDS) }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            lanes.lookup.execute { found.countDown() }
            assertTrue("Find must not wait for a blocked history read", found.await(2, TimeUnit.SECONDS))
            assertEquals(1L, release.count)
        } finally { release.countDown(); lanes.shutdown() }
    }
    @Test fun foregroundQueriesRemainSerial() {
        val lanes = ReadLanes()
        val release = CountDownLatch(1)
        val first = lanes.lookup.submit { release.await(5, TimeUnit.SECONDS) }
        val second = lanes.lookup.submit(java.util.concurrent.Callable { 2 })
        try {
            assertFalse(second.isDone)
            release.countDown(); first.get(2,TimeUnit.SECONDS)
            assertEquals(2,second.get(2,TimeUnit.SECONDS))
        } finally { release.countDown(); lanes.shutdown() }
    }
}
