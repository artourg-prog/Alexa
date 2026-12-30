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
 * 122 (Google list line 5, PR #38 8211547075 / Receipts Cloud 8211552493; Receipts Mac 8211632031). Made-up data only.
 * After the final word Sofia asks the database or shows its saved list, never Google (sign-in, Sheets, Reader findReceipt /
 * receiptReportStatus / addScan, Pickups' web app), also with MASTER's pause off and the database slow or dead. No tap is lost.
 * Before the final word nothing changes. On 120 these fail: there only MASTER's pause rests Google.
 */
class FinalWordNoGoogleTest {
    @get:Rule val tmp = TemporaryFolder()
    private val TX = "r-" + "e".repeat(32)
    private var now = 1798574400000L
    private var final = true
    private var database = "up"                     // up, slow (times out), dead (refuses)
    private var tapAnswer = "PICKED_UP"
    private val db = mutableListOf<String>()
    private val google = mutableListOf<String>()   // every request that would have left for Google
    private val wire: (String, JSONObject) -> String = { fn, b ->
        db += fn
        when (database) {
            "slow" -> throw java.net.SocketTimeoutException("the database took too long")
            "dead" -> throw java.net.ConnectException("the database doesn't answer")
        }
        when (fn) {
            // MASTER's pause is OFF here: only the final word may rest Google
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", now).put("snap", "s$now").put("final", final).put("paused", false)
                .put("orders", JSONArray().put(JSONObject().put("number", "9999201").put("state", "READY").put("tx_id", TX))).toString()
            "shop_put_scan" -> JSONObject().put("ok", true).put("result", "saved").put("final", true).toString()
            "shop_ready_request" -> JSONObject().put("ok", true).put("requestId", b.getJSONObject("p_request").getString("requestId")).put("state", "QUEUED").put("reason", "").toString()
            "shop_ready_contact" -> JSONObject().put("ok", true).put("receipts", JSONArray().put(JSONObject().put("tx_id", TX).put("voided", false))).toString()
            "shop_report_state" -> JSONObject().put("ok", true).put("number", b.optString("p_number")).put("several", false).put("records", JSONArray()).toString()
            "shop_pickup_tap" -> if (tapAnswer == "google decides") JSONObject().put("ok", false).put("error", "google decides").toString()
                else JSONObject().put("ok", true).put("opId", b.getJSONObject("p_tap").getString("opId")).put("result", tapAnswer).toString()
            else -> throw java.io.IOException("HTTP 404")
        }
    }
    /** Google: counted; it answers, so a request that got through would be seen working. */
    private fun google(url: String, b: JSONObject): JSONObject {
        google += b.getString("mode")
        return when (b.getString("mode")) {
            "pickupRequest" -> JSONObject().put("result", "QUEUED")
            "pickupStatus" -> JSONObject().put("states", JSONObject())
            "addScan" -> JSONObject().put("ok", true).put("status", "ADDED").put("txId", TX).put("workday", "2026-12-29")
            "findReceipt" -> JSONObject().put("ok", true).put("receipts", JSONArray())
            else -> JSONObject().put("ok", true).put("state", "QUEUED").put("records", JSONArray())
        }
    }
    private fun dir(): File = tmp.newFolder().also {
        val url = "https://script.google.com/macros/s/made-up/exec"
        File(it, "finish-config.json").writeText(JSONObject().put("url", url).put("secret", "x").put("workers", JSONArray().put("Andrei")).toString())
        File(it, "pickup-config.json").writeText(JSONObject().put("url", url).put("secret", "x").toString())
        File(it, "sheet-key.json").writeText(JSONObject().put("client_email", "made-up@example.invalid").put("private_key", "not a key").toString())
    }
    private fun direct(d: File) = Direct(d, wire = wire, pass = { "e".repeat(64) }, now = { now })
    private fun finishes(d: File) = Finishes(d, poster = ::google, clock = { now }, reads = direct(d))
    private fun pickups(d: File) = Pickups(d, poster = ::google, reads = direct(d), clock = { now })

    @Test fun theFinalWordAloneRestsGoogleAndOnlyFalseTurnsItBack() {
        val d = dir(); final = false; direct(d).orders(); assertFalse(Direct.googleRests(d))
        final = true; now += 1; direct(d).orders()
        assertTrue("final word on, pause off: Google rests", Direct.googleRests(d)); assertFalse(Direct.pauseHeard(d))
        database = "dead"; now += 1; direct(d).orders(); assertTrue("the database dead: kept", Direct.googleRests(d))
        database = "up"; final = false; now += Direct.DOWN_MS + 1; direct(d).orders(); assertFalse("final false: back to Google", Direct.googleRests(d))
    }

    @Test fun noSignInSoNoWaitForGoogle() {
        val d = dir(); direct(d).orders(); database = "dead"
        val t = System.nanoTime()
        try { GoogleAuth(File(d, "sheet-key.json"), "https://www.googleapis.com/auth/spreadsheets.readonly").accessToken(); fail("signed in") }
        catch (e: GoogleRests) { /* before anything is read or sent */ }
        assertTrue("no sign-in wait", System.nanoTime() - t < 1_000_000_000L)
    }

    private fun aDayWith(state: String) {
        val d = dir(); direct(d).orders(); google.clear()
        var sheet = 0
        val f = finishes(d)
        // the order list: the saved copy, never the sheet
        val lists = ListReads({ f.ordersFromDatabase() ?: if (f.googleRests()) throw GoogleRests() else { sheet++; throw java.io.IOException("sheet") } }, clock = { now })
        lists.refresh(); assertFalse(lists.offline)
        database = state; now += 1; lists.refresh(Long.MAX_VALUE)
        assertTrue(lists.offline); assertEquals("the saved copy stays", 1, lists.orders.size); assertEquals("the sheet was read", 0, sheet)
        // a finish scan, a lookup, a report check, a Picked up: all wait for the database
        val i = f.add("Andrei", "9999201", sendSms = true, resolved = f.resolve("9999201"))!!
        assertTrue("kept on the phone", f.get(i.scanId) != null)
        try { f.reportStatus("9999201"); fail("the Reader was asked") } catch (e: java.io.IOException) { }
        val p = pickups(d); assertTrue(p.addOrReuse("9999201", TX))
        for (m in 1..10) { now += 60_000; finishes(d).sync(); pickups(d).sync() }
        assertEquals("Google was asked with the database $state: $google", emptyList<String>(), google)
        assertFalse("not sent yet", pickups(d).latest("9999201", TX)!!.sent)
        // the database answers again: everything goes, once, nothing lost
        database = "up"; now += Direct.DOWN_MS + 1
        val q = pickups(d); q.sync(); val g = finishes(d); g.sync()
        assertEquals("APPLIED", q.latest("9999201", TX)!!.status); assertEquals("db", q.latest("9999201", TX)!!.via)
        assertTrue(g.get(i.scanId)!!.dbYes); assertEquals("ADDED", g.get(i.scanId)!!.scan)
        assertEquals("Google was asked: $google", emptyList<String>(), google)
    }

    @Test fun theDatabaseSlowZeroRequestsToGoogleNothingLost() = aDayWith("slow")
    @Test fun theDatabaseDeadZeroRequestsToGoogleNothingLost() = aDayWith("dead")

    /** 124: with the pickup switch off (before step 3) a Picked up goes to Pickups' web app; everything else stays off Google. */
    @Test fun thePickupSwitchOffATapGoesToPickupsWebAppOnly() {
        val d = dir(); direct(d).orders(); google.clear(); tapAnswer = "google decides"
        val p = pickups(d); assertTrue(p.addOrReuse("9999201", TX)); p.sync(); now += 60_000; pickups(d).sync()
        assertEquals("only Pickups' web app: $google", emptySet<String>(), google.toSet() - setOf("pickupRequest", "pickupStatus"))
        assertEquals(1, google.count { it == "pickupRequest" }); assertTrue("sent", pickups(d).latest("9999201", TX)!!.sent)
        tapAnswer = "PICKED_UP"; now += 60_000; val q = pickups(d); q.sync()
        assertEquals("APPLIED", q.latest("9999201", TX)!!.status)
    }

    @Test fun beforeTheFinalWordGoogleIsAskedAsBefore() {
        val d = dir(); final = false; direct(d).orders(); tapAnswer = "google decides"
        pickups(d).let { it.addOrReuse("9999201", TX); it.sync() }
        finishes(d).let { it.add("Andrei", "9999201", sendSms = false); it.sync() }
        assertTrue(google.containsAll(listOf("pickupRequest", "addScan")))
    }
}
