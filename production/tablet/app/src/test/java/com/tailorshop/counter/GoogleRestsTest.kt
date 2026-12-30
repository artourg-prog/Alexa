package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 119 (database 106; PR #38 8207402394): the Google-off proof. While MASTER is paused Sofia sends not one request to Google: every
 * Google call is counted here, and Google never answers anyway. Nothing is lost: what waited goes on when the pause ends. Made up.
 */
class GoogleRestsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val TX = "r-" + "b".repeat(32)
    private var now = 1798574400000L
    private var final: Boolean? = true
    private var paused: Boolean? = true            // what shop_sofia_orders says; null = a database without 106
    private var down = false
    private var tapAnswer = "PICKED_UP"
    private val db = mutableListOf<String>()
    private val google = mutableListOf<String>()   // every request that would have left for Google
    private val wire: (String, JSONObject) -> String = { fn, b ->
        db += fn
        if (down) throw java.io.IOException("HTTP 503")
        when (fn) {
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", now).put("snap", "s$now")
                .put("orders", JSONArray().put(JSONObject().put("number", "9999002").put("state", "READY").put("tx_id", TX)))
                .also { o -> final?.let { o.put("final", it) }; paused?.let { o.put("paused", it) } }.toString()
            "shop_put_scan" -> JSONObject().put("ok", true).put("result", "saved").put("final", true).toString()
            "shop_ready_request" -> JSONObject().put("ok", true).put("requestId", b.getJSONObject("p_request").getString("requestId")).put("state", "QUEUED").put("reason", "").toString()
            "shop_ready_contact" -> JSONObject().put("ok", true).put("receipts", JSONArray().put(JSONObject().put("tx_id", TX).put("voided", false))).toString()
            "shop_report_state" -> JSONObject().put("ok", true).put("number", b.optString("p_number")).put("several", false).put("records", JSONArray()).toString()
            "shop_pickup_tap" -> if (tapAnswer == "google decides") JSONObject().put("ok", false).put("error", "google decides").toString()
                else JSONObject().put("ok", true).put("opId", b.getJSONObject("p_tap").getString("opId")).put("result", tapAnswer).toString()
            else -> throw java.io.IOException("HTTP 404")
        }
    }
    /** Google: counted, and it never answers (the day without Google). */
    private fun post(url: String, b: JSONObject): JSONObject { google += b.getString("mode"); throw java.net.SocketTimeoutException("Google never answers") }
    private fun answeringGoogle(url: String, b: JSONObject): JSONObject {
        google += b.getString("mode")
        return when (b.getString("mode")) {
            "pickupRequest" -> JSONObject().put("result", "QUEUED")
            "pickupStatus" -> JSONObject().put("states", JSONObject())
            "addScan" -> JSONObject().put("ok", true).put("status", "ADDED").put("txId", TX).put("workday", "2026-12-29")
            else -> JSONObject().put("ok", true).put("state", "QUEUED").put("records", JSONArray())
        }
    }
    private fun dir(): File = tmp.newFolder().also {
        val url = "https://script.google.com/macros/s/made-up/exec"
        File(it, "finish-config.json").writeText(JSONObject().put("url", url).put("secret", "x").put("workers", JSONArray().put("Andrei")).toString())
        File(it, "pickup-config.json").writeText(JSONObject().put("url", url).put("secret", "x").toString())
        File(it, "sheet-key.json").writeText(JSONObject().put("client_email", "made-up@example.invalid").put("private_key", "not a key").toString())
    }
    private fun direct(d: File) = Direct(d, wire = wire, pass = { "b".repeat(64) }, now = { now })

    @Test fun heardOnAListReadKeptAcrossARestartAndTurnedBackOnlyByFalse() {
        val d = dir()
        assertFalse(direct(d).googleRests())
        direct(d).orders(); assertTrue(direct(d).googleRests()); assertTrue(Direct.googleRests(d))
        paused = null; now += 1; direct(d).orders(); assertTrue("an answer without 106 says nothing: kept", direct(d).googleRests())
        down = true; direct(d).orders(); assertTrue("the database down: kept", direct(d).googleRests())
        down = false; paused = false; now += Direct.DOWN_MS + 1; direct(d).orders(); assertFalse("the pause ended", Direct.pauseHeard(d))
        assertTrue(direct(d).finalHeard()); assertTrue("122: after the final word Google still rests", direct(d).googleRests())
    }

    @Test fun noSignInSoNoSheetAndNoDrive() {
        val d = dir(); direct(d).orders()
        try { GoogleAuth(File(d, "sheet-key.json"), "https://www.googleapis.com/auth/spreadsheets.readonly").accessToken(); fail("signed in") }
        catch (e: GoogleRests) { /* before anything is read or sent */ }
        try { GoogleAuth(File(d, "update-key.json"), "https://www.googleapis.com/auth/drive.readonly").accessToken(); fail("signed in") }
        catch (e: GoogleRests) { }
    }

    @Test fun theOrderListKeepsItsLastCopyWhenTheDatabaseIsAwayAndNeverReadsTheSheet() {
        val d = dir(); val reads = direct(d); reads.orders()
        var sheet = 0
        val f = Finishes(d, poster = ::post, clock = { now }, reads = reads)
        val lists = ListReads({ f.ordersFromDatabase() ?: if (f.googleRests()) throw GoogleRests() else { sheet++; throw java.io.IOException("sheet") } }, clock = { now })
        lists.refresh(); assertFalse(lists.offline); assertEquals(1, lists.orders.size)
        down = true; now += 1; lists.refresh(Long.MAX_VALUE)
        assertTrue(lists.offline); assertEquals("the last copy stays", 1, lists.orders.size); assertEquals(0, sheet)
    }

    @Test fun aWholeDayWithTheDatabaseAwayAndBackZeroRequestsToGoogleNothingLostNothingTwice() {
        val d = dir()
        // before the pause: one tap and one ready text went to Google (their answers come from Google only)
        paused = false; final = false; direct(d).orders()
        val p = Pickups(d, poster = ::answeringGoogle, reads = direct(d), clock = { now })
        tapAnswer = "google decides"; p.addOrReuse("9999001", TX); p.sync(); assertEquals("google", p.latest("9999001", TX)!!.via)
        // MASTER paused (and the final word on); Google never answers from here
        paused = true; final = true; tapAnswer = "PICKED_UP"; now += 1; direct(d).orders(); google.clear()
        val f = Finishes(d, poster = ::post, clock = { now }, reads = direct(d))
        val q = Pickups(d, poster = ::post, reads = direct(d), clock = { now })
        val i = f.add("Andrei", "9999002", sendSms = true, resolved = f.resolve("9999002"))!!
        q.addOrReuse("9999002", TX); q.addOrReuse("9999003")          // a tap with its order ID, one without
        f.sync(); q.sync()
        assertTrue(f.get(i.scanId)!!.dbYes); assertEquals("db", f.get(i.scanId)!!.smsVia)
        assertEquals("APPLIED", q.latest("9999002", TX)!!.status)
        assertFalse("no order ID: it waits here", q.latest("9999003")!!.sent)
        // the database goes away too: everything waits, a restart keeps it
        down = true
        for (m in 1..30) { now += 60_000; Finishes(d, poster = ::post, clock = { now }, reads = direct(d)).sync(); Pickups(d, poster = ::post, reads = direct(d), clock = { now }).sync() }
        assertTrue(Finishes(d, poster = ::post, clock = { now }, reads = direct(d)).resolve("9999004").let { !it.ok })   // a lookup: no Reader
        try { Finishes(d, poster = ::post, clock = { now }, reads = direct(d)).reportStatus("9999002"); fail("the Reader was asked") } catch (e: java.io.IOException) { }
        down = false; now += Direct.DOWN_MS + 1
        val again = Pickups(d, poster = ::post, reads = direct(d), clock = { now }); again.sync(); Finishes(d, poster = ::post, clock = { now }, reads = direct(d)).sync()
        assertEquals("Google was asked while paused: $google", emptyList<String>(), google)
        // 120 (finding 4, 8210573128): the tap Google took before the final word is asked at the database after it, with its id
        assertEquals("db", again.latest("9999001", TX)!!.via); assertEquals("APPLIED", again.latest("9999001", TX)!!.status)
        assertEquals(3, db.count { it == "shop_pickup_tap" })            // before the pause once, after the final word once, the order-ID tap once
        // the pause ends: nothing is asked at Google again for it (closed at the database)
        paused = false; now += 1; direct(d).orders()
        val after = Pickups(d, poster = ::answeringGoogle, reads = direct(d), clock = { now }); after.sync()
        assertFalse(google.contains("pickupStatus"))
    }

    @Test fun beforeThePauseTheFallbacksAreAsBefore() {
        val d = dir(); paused = false; final = false; direct(d).orders(); tapAnswer = "google decides"
        val p = Pickups(d, poster = ::answeringGoogle, reads = direct(d), clock = { now })
        p.addOrReuse("9999002", TX); p.sync()
        val f = Finishes(d, poster = ::answeringGoogle, clock = { now }, reads = direct(d))
        f.add("Andrei", "9999002", sendSms = false); f.sync()
        assertTrue(google.containsAll(listOf("pickupRequest", "addScan")))
    }
}
