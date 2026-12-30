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

/** 117 (database 093; PR #38 gaps 4 and 11): once Sofia has heard the final word, nothing new goes to Google; it waits for the database. Made up. */
class FinalWordTest {
    @get:Rule val tmp = TemporaryFolder()
    private val TX = "r-" + "a".repeat(32)
    private var now = 1798574400000L
    private var final: Boolean? = true            // what shop_sofia_orders says; null = a database without 093
    private var scanFinal = true
    private var down = false
    private var tapAnswer = "PICKED_UP"           // or "google decides"
    private val db = mutableListOf<String>()
    private val google = mutableListOf<String>()
    private val wire: (String, JSONObject) -> String = { fn, b ->
        db += fn
        if (down) throw java.io.IOException("HTTP 503")
        when (fn) {
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", now).put("snap", "s$now")
                .put("orders", JSONArray().put(JSONObject().put("number", "9999002").put("state", "READY").put("tx_id", TX)))
                .also { o -> final?.let { o.put("final", it) } }.toString()
            "shop_put_scan" -> JSONObject().put("ok", true).put("result", "saved").put("final", scanFinal).toString()
            "shop_ready_request" -> JSONObject().put("ok", true).put("requestId", b.getJSONObject("p_request").getString("requestId")).put("state", "QUEUED").put("reason", "").toString()
            "shop_ready_contact" -> JSONObject().put("ok", true).put("receipts", JSONArray().put(JSONObject().put("tx_id", TX).put("voided", false))).toString()
            "shop_report_state" -> JSONObject().put("ok", true).put("number", b.optString("p_number")).put("several", false).put("records", JSONArray()).toString()
            "shop_pickup_tap" -> if (tapAnswer == "google decides") JSONObject().put("ok", false).put("error", "google decides").toString()
                else JSONObject().put("ok", true).put("opId", b.getJSONObject("p_tap").getString("opId")).put("result", tapAnswer).toString()
            else -> throw java.io.IOException("HTTP 404")
        }
    }
    private fun post(url: String, b: JSONObject): JSONObject {
        google += b.getString("mode")
        return when (b.getString("mode")) {
            "addScan" -> JSONObject().put("ok", true).put("status", "ADDED").put("txId", TX).put("workday", "2026-12-29")
            "pickupRequest" -> JSONObject().put("result", "QUEUED")
            else -> JSONObject().put("ok", true).put("state", "QUEUED").put("records", JSONArray())
        }
    }
    private fun dir(): File = tmp.newFolder().also {
        val url = "https://script.google.com/macros/s/made-up/exec"
        File(it, "finish-config.json").writeText(JSONObject().put("url", url).put("secret", "x").put("workers", JSONArray().put("Andrei")).toString())
        File(it, "pickup-config.json").writeText(JSONObject().put("url", url).put("secret", "x").toString())
    }
    private fun direct(d: File) = Direct(d, wire = wire, pass = { "a".repeat(64) }, now = { now })

    @Test fun heardOnAListReadKeptAcrossARestartAndTurnedBackOnlyByFalse() {
        val d = dir()
        assertFalse(direct(d).finalHeard())
        direct(d).orders(); assertTrue(direct(d).finalHeard())                // heard, and kept on this device
        final = null; now += 1; direct(d).orders(); assertTrue(direct(d).finalHeard())   // an answer without 093 says nothing: kept
        down = true; direct(d).orders(); assertTrue(direct(d).finalHeard())   // the database down: kept
        down = false; final = false; now += 1; direct(d).orders(); assertFalse(direct(d).finalHeard())   // the shop undid it
    }

    @Test fun afterTheFinalWordAScanGoesOnWithTheDatabasesYesAndGoogleGetsNothing() {
        val d = dir(); direct(d).orders()
        val f = Finishes(d, poster = ::post, clock = { now }, reads = direct(d))
        val i = f.add("Andrei", "9999002", sendSms = true, resolved = f.resolve("9999002"))!!
        f.sync()
        val a = f.get(i.scanId)!!
        assertTrue(a.dbYes); assertEquals("ADDED", a.scan); assertTrue(ReportConfirmation.validDay(a.workday)); assertEquals("db", a.smsVia); assertEquals("QUEUED", a.sms)
        f.sync()
        assertTrue("Google was asked: $google", google.isEmpty())
        assertTrue(db.count { it == "shop_report_state" } >= 1)               // the report check: at the database only
    }

    @Test fun withoutTheDatabasesYesTheScanWaitsAndIsNeverSentToGoogle() {
        val d = dir(); direct(d).orders(); scanFinal = false
        val f = Finishes(d, poster = ::post, clock = { now }, reads = direct(d))
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync(); now += 120_000; f.sync()
        val a = f.get(i.scanId)!!
        assertFalse(a.dbYes); assertEquals("", a.scan); assertEquals("", a.sms)
        assertTrue(google.isEmpty())
        assertEquals(2, db.count { it == "shop_put_scan" })                 // asked at the database again
        scanFinal = true; now += 120_000; f.sync()
        assertEquals("ADDED", f.get(i.scanId)!!.scan)
    }

    @Test fun aReadyTextNeverGoesToTheReaderAfterTheFinalWord() {
        val d = dir(); direct(d).orders()
        val f = Finishes(d, poster = ::post, clock = { now }, reads = direct(d))
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        down = true; f.sync()                                                 // database down: the scan waits, nothing to the Reader
        assertEquals("", f.get(i.scanId)!!.smsVia); assertTrue(google.isEmpty())
        down = false; now += Direct.DOWN_MS + 120_000; f.sync()
        assertEquals("db", f.get(i.scanId)!!.smsVia); assertTrue(google.isEmpty())
    }

    /** 124 (PR #38 8211849519 / 8211930629): a tap the database leaves to Google goes there, also after the final word (117 kept it
     *  here for good); a tap without an order ID still waits. Once the database decides pickups, Google rests for them. */
    @Test fun aPickedUpTapTheDatabaseLeavesToGoogleGoesThereUntilTheDatabaseDecides() {
        val d = dir(); direct(d).orders(); tapAnswer = "google decides"
        val p = Pickups(d, poster = ::post, reads = direct(d), clock = { now })
        p.addOrReuse("9999002", TX); p.sync()
        assertEquals("google", p.latest("9999002", TX)!!.via); assertTrue(google.contains("pickupRequest"))
        p.addOrReuse("9999003"); p.sync()                                     // no order ID: waits (117)
        assertEquals("", p.latest("9999003")!!.via); assertFalse(p.latest("9999003")!!.sent)
        tapAnswer = "PICKED_UP"; now += Direct.DOWN_MS + 1; p.sync()          // step 3: the database decides
        assertEquals("APPLIED", p.latest("9999002", TX)!!.status); assertEquals("db", p.latest("9999002", TX)!!.via)
        val asked = google.size; now += 60_000; p.sync(); p.sync()
        assertEquals("Google rests for pickups once the database decides: $google", asked, google.size)
    }

    @Test fun beforeTheFinalWordEverythingIsAsBefore() {
        val d = dir(); final = false; direct(d).orders(); tapAnswer = "google decides"
        val p = Pickups(d, poster = ::post, reads = direct(d), clock = { now })
        p.addOrReuse("9999002", TX); p.sync()
        assertEquals("google", p.latest("9999002", TX)!!.via)
        val f = Finishes(d, poster = ::post, clock = { now }, reads = direct(d))
        f.add("Andrei", "9999002", sendSms = false); f.sync()
        assertTrue(google.containsAll(listOf("pickupRequest", "addScan")))     // as before: Google gets both
    }
}
