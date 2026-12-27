package com.tailorshop.counter

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Owner 12-27, 26645: the receipt was in the report while Sofia still said "Pending", because each pass asked about every old entry. */
class FastStatusTest {
    @get:Rule val tmp = TemporaryFolder()
    private val t0 = 1_798_401_582_000L
    private var now = t0
    private var status = "ACCEPTED"
    private val asked = mutableListOf<String>()
    private lateinit var dir: File

    private fun queue(): Finishes {
        dir = tmp.newFolder()
        File(dir, "finish-config.json").writeText("""{"url":"https://fake.test","secret":"test","workers":["Artour"]}""")
        return Finishes(dir, poster = { _, b ->
            asked += b.getString("mode") + ":" + (b.optString("scanId").ifEmpty { b.optJSONObject("scan")?.optString("receipt") ?: b.optString("number") })
            JSONObject().put("ok", true).put("status", status).put("workday", "2026-12-27")
        }, clock = { now })
    }

    @Test fun oldEntriesAreNotAskedAgainOnEveryPassButTheFreshOneIs() {
        val f = queue()
        repeat(20) { f.add("Artour", "${10000 + it}", false, t0 - 3 * 24 * 3600_000L) }
        f.sync(); asked.clear()
        val fresh = f.add("Artour", "26645", false, now)!!
        f.sync()
        assertEquals(listOf("addScan:26645"), asked)
        repeat(3) { now += 5_000; asked.clear(); f.sync(); assertEquals(listOf("scanStatus:${fresh.scanId}"), asked) }
    }

    @Test fun oldEntriesStillGetTheirTurn() {
        val f = queue()
        val old = f.add("Artour", "10000", false, t0 - 3 * 24 * 3600_000L)!!
        f.sync(); asked.clear()
        now += 9 * 60_000L; f.sync(); assertTrue(asked.isEmpty())
        now += 60_000L; f.sync(); assertEquals(listOf("scanStatus:${old.scanId}"), asked)
    }

    @Test fun theLineChangesOnThePassAfterTheTabletApplied() {
        val f = queue()
        val i = f.add("Artour", "26645", false, now)!!
        f.sync(); assertEquals("Sent · waiting for the Daily Report tablet", Finishes.overviewLine(f.get(i.scanId)!!))
        assertTrue(f.freshUnfinished())
        status = "ADDED"; now += 5_000; f.sync()
        assertTrue(Finishes.overviewLine(f.get(i.scanId)!!).startsWith("Applied on tablet"))
        now += Finishes.FRESH_MS; assertFalse(f.freshUnfinished())
    }

    @Test fun workNeverSentIsAlwaysDueAndAScreenWaitingAsksAtOnce() {
        val f = queue(); status = ""
        val i = f.add("Artour", "26645", false, t0 - 3 * 24 * 3600_000L)!!
        f.sync(); asked.clear(); f.sync(); assertEquals(listOf("addScan:26645"), asked)
        status = "ACCEPTED"; f.sync(); asked.clear(); f.sync(); assertTrue(asked.isEmpty())
        f.sync(i.scanId); assertEquals(listOf("scanStatus:${i.scanId}"), asked)
    }

    @Test fun theBackgroundJobComesBackSoonOnlyForFreshWork() {
        assertEquals(10_000L, QueueJob.retryDelay(true, false, true)); assertEquals(60_000L, QueueJob.retryDelay(true, false))
        assertEquals(0L, QueueJob.retryDelay(true, true, true))
    }

    @Test fun aRoundTakesOnlyAFewOldOnesAndEveryOldOneGetsItsTurn() {
        val f = queue()
        repeat(20) { f.add("Artour", "${10000 + it}", false, t0 - 3 * 24 * 3600_000L) }
        f.sync(); assertEquals(20, asked.count { it.startsWith("addScan") }) // never sent: all go out at once
        now += 11 * 60_000L
        val fresh = f.add("Artour", "26645", false, now)!!
        val seen = mutableSetOf<String>()
        repeat(7) { asked.clear(); f.sync(); assertTrue(asked.size <= 1 + Finishes.OLD_PER_PASS); assertTrue(asked.first().endsWith(if (it == 0) "26645" else fresh.scanId)); seen += asked.drop(1); now += 5_000 }
        assertEquals(20, seen.size)
    }
}
