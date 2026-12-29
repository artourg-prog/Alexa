package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket

/**
 * 113, "a test with Google disconnected" (Receipts Mac 2026-12-29): every Google address unreachable, the shop database (made up here) answering.
 * What still works, what waits for Google, and that nothing is lost or done twice. Made-up data; no text, no pickup, nothing live.
 */
class GoogleOffTest {
    @get:Rule val tmp = TemporaryFolder()
    private val TX = "r-" + "a".repeat(32)

    /** The shop database, made up: the live functions Sofia calls, with their answer shapes. */
    private class Db {
        var scanFinal = true                    // 019: its yes is enough (an approved worker, one receipt, not voided)
        var pickupSwitch = false                // 035: off = "google decides" for every tap
        var lostTap = false
        val calls = mutableListOf<String>()
        val ready = mutableMapOf<String, String>()
        val taps = mutableMapOf<String, String>()
        val wire: (String, JSONObject) -> String = wire@{ fn, b ->
            calls += fn
            when (fn) {
                "shop_put_scan" -> JSONObject().put("ok", true).put("result", "saved").put("final", scanFinal).toString()
                "shop_ready_request" -> { val id = b.getJSONObject("p_request").getString("requestId"); ready.getOrPut(id) { "QUEUED" }
                    JSONObject().put("ok", true).put("requestId", id).put("state", ready[id]).put("reason", "").toString() }
                "shop_ready_contact" -> JSONObject().put("ok", true).put("receipts", JSONArray().put(JSONObject().put("tx_id", "r-" + "a".repeat(32)).put("voided", false))).toString()
                "shop_directory" -> JSONObject().put("ok", true).put("as_of", 1).put("workers", JSONArray().put("Andrei").put("Boris")).toString()
                "shop_report_state" -> JSONObject().put("ok", true).put("number", b.optString("p_number")).put("several", false)
                    .put("records", if (b.optString("p_number") == "9999002") JSONArray().put(JSONObject().put("workday", "2026-12-29").put("worker", "Andrei")) else JSONArray()).toString()
                "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", 1798574400000L).put("snap", "s1")
                    .put("orders", JSONArray().put(JSONObject().put("number", "9999002").put("state", "READY").put("customer", "Made Up").put("tx_id", "r-" + "a".repeat(32)))).toString()
                "shop_pickup_tap" -> {
                    val t = b.getJSONObject("p_tap")
                    if (!pickupSwitch) JSONObject().put("ok", false).put("error", "google decides").toString()
                    else { taps.getOrPut(t.getString("opId")) { "PICKED_UP" }
                        if (lostTap) throw java.net.SocketTimeoutException()
                        JSONObject().put("ok", true).put("opId", t.getString("opId")).put("result", taps[t.getString("opId")]).toString() }
                }
                else -> throw java.io.IOException("HTTP 404")
            }
        }
    }

    /** Google: unreachable (as with no network to it), or back. Counts every attempt. */
    private class Google {
        var off = true
        val calls = mutableListOf<String>()
        fun post(url: String, b: JSONObject): JSONObject {
            calls += b.getString("mode")
            if (off) throw java.net.UnknownHostException("script.google.com")
            return when (b.getString("mode")) {
                "addScan" -> JSONObject().put("ok", true).put("status", "ADDED").put("receiptId", "r-" + "a".repeat(32)).put("txId", "r-" + "a".repeat(32)).put("workday", "2026-12-29")
                "pickupRequest" -> JSONObject().put("result", "QUEUED")
                "pickupStatus" -> JSONObject().put("states", JSONObject())
                "receiptReportStatus" -> JSONObject().put("ok", true).put("records", JSONArray())
                else -> JSONObject().put("ok", true).put("state", "QUEUED")
            }
        }
    }

    private fun dir(url: String = "https://script.google.com/macros/s/made-up/exec"): File = tmp.newFolder().also {
        File(it, "finish-config.json").writeText(JSONObject().put("url", url).put("secret", "x").put("workers", JSONArray().put("Andrei")).toString())
        File(it, "pickup-config.json").writeText(JSONObject().put("url", url).put("secret", "x").toString())
    }
    private var now = 1798574400000L
    private fun direct(d: File, db: Db) = Direct(d, wire = db.wire, pass = { "a".repeat(64) }, now = { now })
    private fun finishes(d: File, db: Db, g: Google?) = Finishes(d, poster = g?.let { it::post }, clock = { now }, reads = direct(d, db))

    @Test fun aFinishScanGoesOnFromTheDatabaseAndTheReadyTextIsAskedThere() {
        val d = dir(); val db = Db(); val g = Google(); val f = finishes(d, db, g)
        val i = f.add("Andrei", "9999002", sendSms = true, resolved = f.resolve("9999002"))!!
        assertEquals(TX, i.expectedTx)                                         // the receipt lookup: the database, not Google
        f.sync()
        val a = f.get(i.scanId)!!
        assertTrue(a.dbYes)
        assertEquals("", a.scan)                                               // Google's own answer: none yet
        assertEquals("Saved for Andrei", Finishes.scanText(a, false))
        assertEquals("Сохранено для Andrei", Finishes.scanText(a, true))
        assertEquals("db", a.smsVia); assertEquals("QUEUED", a.sms)            // the ready request: in the database, once
        assertEquals(1, db.ready.size)
        assertEquals(listOf("addScan"), g.calls)                               // Google was tried once and still gets the scan later
        // Google back: it gets the same scan; its yes is taken; no second ready request anywhere
        now += Finishes.GOOGLE_DOWN_MS + 1; g.off = false
        f.sync()
        val b = f.get(i.scanId)!!
        assertEquals("ADDED", b.scan)
        assertEquals(1, db.ready.size); assertEquals(0, g.calls.count { it == "pickup" })
    }

    @Test fun withoutTheDatabasesYesNothingGoesOnUntilGoogleAnswers() {
        val d = dir(); val db = Db().apply { scanFinal = false }; val g = Google(); val f = finishes(d, db, g)
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync()
        val a = f.get(i.scanId)!!
        assertFalse(a.dbYes); assertEquals("", a.scan); assertEquals("", a.sms)
        assertEquals("Sending…", Finishes.scanText(a, false))
        assertTrue(db.ready.isEmpty())
    }

    @Test fun aRestartKeepsTheDatabasesYes() {
        val d = dir(); val db = Db(); val f = finishes(d, db, Google())
        val i = f.add("Andrei", "9999002", sendSms = false)!!
        f.sync()
        assertTrue(finishes(d, db, Google()).get(i.scanId)!!.dbYes)
    }

    @Test fun oneGoogleFailureDoesNotMakeEveryEntryWaitItsOwnTimeout() {
        val d = dir(); val db = Db(); val g = Google(); val f = finishes(d, db, g)
        repeat(5) { f.add("Andrei", "999900$it", sendSms = true) }
        f.sync()
        assertEquals(1, g.calls.size)                                          // one try, not five 25-second waits
        assertEquals(5, db.ready.size)                                         // every ready request still made, in the database
        now += Finishes.GOOGLE_DOWN_MS + 1; f.sync()
        assertEquals(2, g.calls.size)                                          // a minute later: tried again, once
    }

    @Test fun listsWorkersReportAndLookupNeedNoGoogle() {
        val d = dir(); val db = Db(); val f = finishes(d, db, Google())
        assertNotNull(f.ordersFromDatabase())
        assertEquals(Finishes.Resolution(true, TX), f.resolve("9999002"))
        assertTrue(f.reportStatus("9999002").optBoolean("ok"))                 // a receipt in a saved report: the database's answer
        // Known gap (listed, not Sofia's): no record in the database's copy → only Google can say "not in any report".
        assertTrue(runCatching { f.reportStatus("9999003") }.exceptionOrNull() is java.io.IOException)
        f.refreshDirectory()
        assertEquals(listOf("Andrei", "Boris"), direct(d, db).cachedWorkers())
    }

    @Test fun pickupTapsWaitForGoogleWhileTheSwitchIsOffAndAreNeverLost() {
        val d = dir(); val db = Db(); val g = Google()
        val p = Pickups(d, poster = g::post, reads = direct(d, db), clock = { now })
        assertTrue(p.addOrReuse("9999002", TX))
        p.sync()
        val r = p.latest("9999002", TX)!!
        assertEquals("google", r.via); assertFalse(r.sent)                     // switch off: the database saved nothing; Google unreachable
        assertEquals(listOf("pickupRequest"), g.calls)
        g.off = false; now += Finishes.GOOGLE_DOWN_MS + 1; p.sync()
        assertEquals("QUEUED", p.latest("9999002", TX)!!.status)               // Google back: sent as today
        assertEquals(1, db.calls.count { it == "shop_pickup_tap" })            // and never to the database again
    }

    @Test fun withTheSwitchOnATapIsDecidedInTheDatabaseAndGoogleIsNeverAsked() {
        val d = dir(); val db = Db().apply { pickupSwitch = true }; val g = Google()
        val p = Pickups(d, poster = g::post, reads = direct(d, db), clock = { now })
        p.addOrReuse("9999002", TX)
        val o = p.sync()
        assertEquals("APPLIED", p.latest("9999002", TX)!!.status)
        assertEquals(1, o.confirmed.size)
        assertTrue(g.calls.isEmpty())
    }

    @Test fun aLostAnswerFromTheDatabaseIsAskedThereAgainNeverAtGoogle() {
        val d = dir(); val db = Db().apply { pickupSwitch = true; lostTap = true }; val g = Google().apply { off = false }
        val p = Pickups(d, poster = g::post, reads = direct(d, db), clock = { now })
        p.addOrReuse("9999002", TX)
        p.sync()
        assertEquals("db", p.latest("9999002", TX)!!.via)
        db.lostTap = false; now += Direct.DOWN_MS + 1
        val again = Pickups(d, poster = g::post, reads = direct(d, db), clock = { now })         // also across a restart
        again.sync()
        assertEquals("APPLIED", again.latest("9999002", TX)!!.status)
        assertEquals(1, db.taps.size)
        assertTrue(g.calls.isEmpty())
    }

    @Test fun aTapWithoutItsOrderIdGoesToGoogleAsToday() {
        val d = dir(); val db = Db().apply { pickupSwitch = true }; val g = Google().apply { off = false }
        val p = Pickups(d, poster = g::post, reads = direct(d, db), clock = { now })
        p.addOrReuse("9999002")
        p.sync()
        assertEquals("pickupRequest", g.calls.first())
        assertTrue(db.calls.none { it == "shop_pickup_tap" })
    }

    /** The real HTTP code: Google's name doesn't resolve, then Google accepts but never answers (a dead network path). */
    @Test fun theRealConnectionCodeWithGoogleUnreachable() {
        val db = Db()
        val f1 = finishes(dir("https://sofia-google-off.invalid/exec"), db, null)
        val i = f1.add("Andrei", "9999002", sendSms = true)!!
        var t = System.nanoTime(); f1.sync()
        val dnsMs = (System.nanoTime() - t) / 1_000_000
        assertTrue(f1.get(i.scanId)!!.dbYes); assertEquals("QUEUED", f1.get(i.scanId)!!.sms)
        ServerSocket(0).use { hole ->
            val f2 = finishes(dir("http://127.0.0.1:${hole.localPort}/exec"), db, null)
            repeat(3) { f2.add("Andrei", "999900$it", sendSms = true) }
            t = System.nanoTime(); f2.sync()
            val holeMs = (System.nanoTime() - t) / 1_000_000
            assertTrue(f2.all().all { it.dbYes && it.sms == "QUEUED" })
            assertTrue("three entries waited ${holeMs} ms", holeMs < 2 * 25_000)   // one 25 s wait, not three
            println("google-off timing: name not found ${dnsMs} ms; no answer ${holeMs} ms for 3 entries (one wait)")
        }
    }
}
