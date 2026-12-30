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
 * 123 (PR #38 8211849519, Active Orders Mac; Receipts Mac's tests). Made-up data only.
 * Between the final word and step 3 the database answers "google decides": a Picked up then goes to Pickups' web app, as before
 * 117. On 120 it waited for good, and after 24 h it was never sent. MASTER's pause is off here, as tonight.
 */
class PickupsBeforeStep3Test {
    @get:Rule val tmp = TemporaryFolder()
    private val TX = "r-" + "f".repeat(32)
    private var now = System.currentTimeMillis()
    private var step3 = false                       // the pickup switch: the database decides
    private var down = false
    private val taps = mutableListOf<String>()      // op ids the database was asked with
    private val requests = mutableListOf<String>()  // request ids sent to Pickups' web app (pickupRequest)
    private val google = mutableListOf<String>()
    private val googleState = mutableMapOf<String, String>()
    private val wire: (String, JSONObject) -> String = { fn, b ->
        if (down) throw java.io.IOException("HTTP 503")
        when (fn) {
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", now).put("snap", "s$now").put("final", true).put("paused", false)
                .put("orders", JSONArray()).toString()
            "shop_pickup_tap" -> { val op = b.getJSONObject("p_tap").getString("opId"); taps += op
                if (!step3) JSONObject().put("ok", false).put("error", "google decides").toString()
                else JSONObject().put("ok", true).put("opId", op)
                    // the database already has what Google applied (one-way copy), else it records it now
                    .put("result", if (googleState[op] == "APPLIED") "ALREADY" else "PICKED_UP").toString() }
            else -> throw java.io.IOException("HTTP 404")
        }
    }
    private fun web(url: String, b: JSONObject): JSONObject {
        google += b.getString("mode")
        return when (b.getString("mode")) {
            "pickupRequest" -> { val id = b.getString("requestId"); requests += id; googleState.putIfAbsent(id, "QUEUED"); JSONObject().put("result", "QUEUED") }
            "pickupStatus" -> JSONObject().put("states", JSONObject().also { s -> b.getJSONArray("requestIds").let { a -> for (k in 0 until a.length()) googleState[a.getString(k)]?.let { s.put(a.getString(k), it) } } })
            else -> JSONObject()
        }
    }
    private fun dir(): File = tmp.newFolder().also {
        File(it, "pickup-config.json").writeText(JSONObject().put("url", "https://script.google.com/macros/s/made-up/exec").put("secret", "x").toString())
    }
    private fun direct(d: File) = Direct(d, wire = wire, pass = { "f".repeat(64) }, now = { now })
    private fun pickups(d: File) = Pickups(d, poster = ::web, reads = direct(d), clock = { now })
    /** A tap's time comes from the real clock: make the saved ones older, as after a day. */
    private fun age(d: File, ms: Long) {
        val f = File(d, "pickup-queue.json"); val a = JSONArray(f.readText())
        for (k in 0 until a.length()) a.getJSONObject(k).let { it.put("at", it.getLong("at") - ms) }
        f.writeText(a.toString())
    }

    private fun setUp(): File = dir().also { direct(it).orders(); assertTrue(Direct.finalHeard(it)); assertTrue(Direct.googleRests(it)); assertFalse(Direct.pickupsRestGoogle(it)) }

    @Test fun googleDecidesGoesToTheWebAppOnce() {
        val d = setUp(); val p = pickups(d)
        assertTrue(p.addOrReuse("9999301", TX)); p.sync()
        val r = p.latest("9999301", TX)!!
        assertEquals("google", r.via); assertTrue("sent", r.sent); assertEquals("QUEUED", r.status)
        for (m in 1..5) { now += 60_000; pickups(d).sync() }
        assertEquals("to the web app once", listOf(r.id), requests)
        googleState[r.id] = "APPLIED"; now += 60_000; pickups(d).sync()
        assertEquals("APPLIED", pickups(d).latest("9999301", TX)!!.status); assertEquals(1, requests.size)
    }

    @Test fun aDoubleTapIsOneRequest() {
        val d = setUp(); val p = pickups(d)
        assertTrue(p.addOrReuse("9999302", TX)); assertTrue(p.addOrReuse("9999302", TX)); p.sync()
        assertTrue(pickups(d).addOrReuse("9999302", TX)); pickups(d).sync()
        assertEquals(1, requests.size)
    }

    @Test fun theDatabaseDownThenBack() {
        val d = setUp(); down = true
        val p = pickups(d); assertTrue(p.addOrReuse("9999303", TX)); p.sync()
        assertFalse("waits while the database can't say who decides (117)", p.latest("9999303", TX)!!.sent); assertEquals(0, requests.size)
        down = false; now += Direct.DOWN_MS + 1; pickups(d).sync()
        val r = pickups(d).latest("9999303", TX)!!
        assertTrue(r.sent); assertEquals("google", r.via); assertEquals(listOf(r.id), requests)
    }

    @Test fun aTapWaitingWhenStep3ComesOnIsClosedAtTheDatabaseOnceNeverTwice() {
        val d = setUp(); val p = pickups(d)
        p.addOrReuse("9999304", TX); p.sync()                                  // Google has it, QUEUED, not applied yet
        val id = p.latest("9999304", TX)!!.id
        step3 = true; now += 60_000; taps.clear()
        val q = pickups(d); q.sync(); pickups(d).sync(); pickups(d).sync()
        assertEquals("asked at the database with its own id, once", listOf(id), taps)
        assertEquals("APPLIED", pickups(d).latest("9999304", TX)!!.status); assertEquals("db", pickups(d).latest("9999304", TX)!!.via)
        assertEquals("never sent to the web app twice", 1, requests.size)
        // a tap Google already applied: the database says so, nothing twice
        val d2 = setUp(); step3 = false; val p2 = pickups(d2); p2.addOrReuse("9999305", TX); p2.sync()
        googleState[p2.latest("9999305", TX)!!.id] = "APPLIED"; step3 = true; now += 60_000; pickups(d2).sync()
        assertTrue(pickups(d2).latest("9999305", TX)!!.status in Pickups.DONE)
    }

    @Test fun noTapIsLeftUnsentForADay() {
        val d = setUp()
        val p = pickups(d); p.addOrReuse("9999306", TX); p.sync()             // between the final word and step 3
        assertTrue("sent at once, not left waiting", p.latest("9999306", TX)!!.sent)
        age(d, 25 * 3600_000L); val q = pickups(d); val out = q.sync()         // a day later
        val r = q.latest("9999306", TX)!!
        assertFalse("not turned into NEEDS_CHECK", r.status == "NEEDS_CHECK"); assertTrue(out.problems.isEmpty())
        googleState[r.id] = "APPLIED"; pickups(d).sync()
        assertEquals("APPLIED", pickups(d).latest("9999306", TX)!!.status); assertEquals(1, requests.size)
    }

    @Test fun noOrderIdAfterTheFinalWordStillWaits() {
        val d = setUp(); val p = pickups(d); p.addOrReuse("9999307"); p.sync()
        assertFalse(p.latest("9999307")!!.sent); assertEquals(0, requests.size)
    }
}
