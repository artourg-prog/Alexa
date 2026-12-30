package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 135 (Art, supabase-only; PR #38 8236981827 section 3, 8236999007): a device with none of the old Google files (finish-config.json,
 * pickup-config.json, sheet-key.json). After the final word it works from the shop's database alone; before it, as in 132. Made-up data.
 */
class NoGoogleFilesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val TX = "r-" + "a1".repeat(16)
    private var now = System.currentTimeMillis()
    private var tick = 0L
    private var final = true
    private var up = true
    private var takesTaps = true
    private var workersWhole = true
    private val db = mutableListOf<String>()
    private val scans = mutableMapOf<String, Int>()
    private val taps = mutableMapOf<String, Int>()
    private val google = mutableListOf<String>()
    private val notes = mutableListOf<JSONObject>()

    private val wire: (String, JSONObject) -> String = { fn, b ->
        db += fn
        if (!up) throw java.net.ConnectException("the database doesn't answer")
        when (fn) {
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", now).put("snap", "s$now$final").put("final", final).put("paused", false)
                .put("orders", JSONArray().put(JSONObject().put("tx_id", TX).put("number", "9999501").put("date", "12/30/26").put("state", "READY")
                    .put("customer", "Made Up").put("phone_last4", "0101").put("total_cents", 1000))).toString()
            "shop_put_scan" -> { val id = b.getJSONObject("p_scan").getString("scanId"); scans[id] = (scans[id] ?: 0) + 1
                JSONObject().put("ok", true).put("result", "saved").put("final", true).toString() }
            "shop_ready_request" -> JSONObject().put("ok", true).put("requestId", b.getJSONObject("p_request").getString("requestId")).put("state", "QUEUED").put("reason", "").toString()
            "shop_report_state" -> JSONObject().put("ok", true).put("number", b.optString("p_number")).put("several", false).put("records", JSONArray()).toString()
            "shop_directory" -> JSONObject().put("ok", workersWhole).put("workers", JSONArray().put("Ana Test").put("Boris Test")).toString()
            "shop_pickup_tap" -> { val op = b.getJSONObject("p_tap").getString("opId")
                if (!takesTaps) JSONObject().put("ok", false).put("error", "google decides").toString()
                else { taps[op] = (taps[op] ?: 0) + 1; JSONObject().put("ok", true).put("opId", op).put("result", "PICKED_UP").toString() } }
            "shop_device_notes" -> { notes += b; JSONObject().put("ok", true).toString() }
            else -> throw java.io.IOException("HTTP 404")
        }
    }
    private fun direct(d: File) = Direct(d, wire = wire, pass = { "a".repeat(64) }, now = { now })
    private fun web(url: String, b: JSONObject): JSONObject { google += b.getString("mode"); return JSONObject().put("ok", true).put("result", "QUEUED") }
    private fun finishes(d: File) = Finishes(d, poster = ::web, clock = { now }, reads = direct(d))
    private fun pickups(d: File) = Pickups(d, poster = ::web, reads = direct(d), clock = { now })
    /** The app's own list read (TouchActivity): the database, else the sheet unless Google rests. No key file in [d]. */
    private fun lists(d: File, f: Finishes) = ListReads({ f.ordersFromDatabase() ?: if (f.googleRests()) throw GoogleRests() else Sheets(File(d, "sheet-key.json")).readAll() }, { _, _, _ -> }, ticks = { ++tick })   // its own clock: two reads in one millisecond would share one
    private fun later() { now += Direct.DOWN_MS + 1 }

    @Test fun aDeviceWithoutTheOldFilesDoesAllItsWorkAfterTheFinalWord() {
        val d = tmp.newFolder(); val f = finishes(d); val p = pickups(d); val l = lists(d, f)
        l.refresh()
        assertFalse("the database gave the list: access, without a key", l.denied); assertEquals(1, l.orders.size)
        assertTrue(f.configured()); assertTrue(p.configured())
        f.refreshDirectory(); assertEquals(listOf("Ana Test", "Boris Test"), f.workers())
        val i = f.add("Ana Test", "9999501", sendSms = true)!!; f.sync()
        assertEquals("ADDED", f.get(i.scanId)!!.scan); assertEquals("QUEUED", f.get(i.scanId)!!.sms); assertEquals(1, scans[i.scanId])
        assertTrue(p.addOrReuse("9999501", TX)); p.sync()
        assertEquals("APPLIED", p.latest("9999501", TX)!!.status); assertEquals(1, taps.size)
        f.reportWaiting("135", p.waitingTaps()); assertEquals("0", notes.last().getJSONObject("p_state").getString("waiting"))
        assertEquals("nothing at Google", emptyList<String>(), google)
        assertEquals("no old file was made", emptyList<String>(), d.list()!!.filter { it.endsWith("-config.json") || it.endsWith("-key.json") })
    }

    @Test fun workKeptWhileTheDatabaseIsAwayGoesOnceWhenItIsBack() {
        val d = tmp.newFolder(); direct(d).orders(); up = false
        val f = finishes(d); val p = pickups(d); val i = f.add("Ana Test", "9999501", sendSms = false)!!; p.addOrReuse("9999501", TX)
        f.sync(); p.sync()
        assertEquals("", f.get(i.scanId)!!.scan); assertEquals(1, f.waitingSaves()); assertEquals(1, p.waitingTaps())
        assertTrue("the background job comes back", SwitchDay.jobAgain(QueueJob.unfinished(f, p), true, f.databaseDown() || p.databaseDown()))
        up = true; later(); val g = finishes(d); val q = pickups(d); g.sync(); q.sync(); g.sync(); q.sync()
        assertEquals("ADDED", g.get(i.scanId)!!.scan); assertEquals(1, scans[i.scanId]); assertEquals(listOf(1), taps.values.toList())
        assertEquals(emptyList<String>(), google)
    }

    @Test fun beforeTheFinalWordTheFilesAreStillNeededAndNothingIsSent() {
        val d = tmp.newFolder(); final = false; direct(d).orders(); db.clear()
        val f = finishes(d); val p = pickups(d)
        assertFalse(f.configured()); assertFalse(p.configured())
        f.add("Ana Test", "9999501", sendSms = false); p.addOrReuse("9999501", TX); f.sync(); p.sync()
        assertEquals(emptyList<String>(), db); assertEquals(emptyList<String>(), google)
    }

    @Test fun theWayBackLosesNothingAndSendsNothingTwice() {
        val d = tmp.newFolder(); direct(d).orders(); up = false
        val f = finishes(d); val p = pickups(d); val i = f.add("Ana Test", "9999501", sendSms = false)!!; p.addOrReuse("9999501", TX); f.sync(); p.sync()
        // the shop goes back: the database leaves taps to Google, which this device never had
        up = true; takesTaps = false; later(); pickups(d).sync()
        assertFalse("kept, not called sent", pickups(d).latest("9999501", TX)!!.sent)
        final = false; later(); direct(d).orders(); finishes(d).sync(); pickups(d).sync()
        assertEquals("the finish waits here", 1, finishes(d).waitingSaves()); assertEquals("the tap waits here", 1, pickups(d).waitingTaps())
        // forward again
        final = true; takesTaps = true; later(); direct(d).orders(); val g = finishes(d); val q = pickups(d); g.sync(); q.sync(); g.sync(); q.sync()
        assertEquals("ADDED", g.get(i.scanId)!!.scan); assertEquals("APPLIED", q.latest("9999501", TX)!!.status)
        assertEquals(1, scans[i.scanId]); assertEquals(listOf(1), taps.values.toList()); assertEquals(emptyList<String>(), google)
    }

    @Test fun anUnreadableOldFileNoLongerStopsTheWork() {
        val d = tmp.newFolder(); direct(d).orders()
        File(d, "finish-config.json").writeText("not json"); File(d, "pickup-config.json").writeText("")
        val f = finishes(d); val p = pickups(d); val i = f.add("Ana Test", "9999501", sendSms = false)!!; p.addOrReuse("9999501", TX)
        f.sync(); p.sync()
        assertEquals("ADDED", f.get(i.scanId)!!.scan); assertEquals("APPLIED", p.latest("9999501", TX)!!.status)
    }

    @Test fun withoutAnyWorkersAScreenAsksAgainButAKeptListIsNotAskedForTenMinutes() {
        val d = tmp.newFolder(); workersWhole = false; val f = finishes(d)
        f.refreshDirectory(); assertEquals(emptyList<String>(), f.workers())
        workersWhole = true; f.refreshDirectory(); assertEquals(2, f.workers().size)
        val asked = db.count { it == "shop_directory" }; f.refreshDirectory(); assertEquals(asked, db.count { it == "shop_directory" })
    }

    @Test fun noKeyAndNoAnswerFromTheDatabaseIsNoAccessOnlyBeforeTheFinalWord() {
        val d = tmp.newFolder(); up = false; val f = finishes(d); val l = lists(d, f)
        assertTrue(runCatching { l.refresh() }.isFailure); assertTrue("a new device the shop hasn't let in: no access", l.denied)
        up = true; later(); l.refresh(); assertFalse(l.denied)
        up = false; later(); l.refresh(); assertTrue(l.offline); assertFalse("the database is away: offline, not refused", l.denied)
    }
}
