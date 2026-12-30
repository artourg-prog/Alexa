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

/** 114: Sofia's count of waiting saves into shop.device_state (016, shop_device_notes), as the Receipts devices report theirs
 *  (Receipts Cloud, 24ht-daily-report PR #38 8183389578). A made-up database; numbers only leave the tablet. */
class WaitingCountTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Db {
        var scanFinal = true
        var mode = "live"                       // live | waiting (not approved yet) | down
        val states = mutableListOf<JSONObject>()
        val bodies = mutableListOf<String>()
        val wire: (String, JSONObject) -> String = wire@{ fn, b ->
            if (fn == "shop_device_notes") {
                bodies += b.toString()
                if (mode == "down") throw java.net.SocketTimeoutException()
                if (mode == "waiting") return@wire JSONObject().put("ok", false).put("error", "waiting for approval").toString()
                assertEquals(0, b.getJSONArray("p_notes").length())
                states += b.getJSONObject("p_state"); return@wire JSONObject().put("ok", true).toString()
            }
            when (fn) {
                "shop_put_scan" -> JSONObject().put("ok", true).put("result", "saved").put("final", scanFinal).toString()
                "shop_pickup_tap" -> JSONObject().put("ok", false).put("error", "google decides").toString()   // 035's switch off
                "shop_ready_request" -> JSONObject().put("ok", true).put("requestId", b.getJSONObject("p_request").getString("requestId")).put("state", "QUEUED").toString()
                else -> JSONObject().put("ok", false).put("error", "no copy").toString()
            }
        }
    }

    private var now = 1798574400000L
    private var googleOff = true
    private var googleSays = "ADDED"
    private fun google(url: String, b: JSONObject): JSONObject {
        if (googleOff) throw java.net.UnknownHostException("script.google.com")
        return when (b.getString("mode")) {
            "addScan", "scanStatus" -> JSONObject().put("ok", true).put("status", googleSays).put("workday", "2026-12-29")
            "pickupRequest" -> JSONObject().put("result", "QUEUED")
            else -> JSONObject().put("ok", true).put("records", JSONArray())
        }
    }
    private fun dir(): File = tmp.newFolder().also {
        File(it, "finish-config.json").writeText("{\"url\":\"https://script.google.com/made-up\",\"secret\":\"x\",\"workers\":[\"Andrei\"]}")
        File(it, "pickup-config.json").writeText("{\"url\":\"https://script.google.com/made-up\",\"secret\":\"x\"}")
    }
    private fun direct(d: File, db: Db) = Direct(d, wire = db.wire, pass = { "a".repeat(64) }, now = { now })
    private fun finishes(d: File, db: Db) = Finishes(d, poster = ::google, clock = { now }, reads = direct(d, db))

    @Test fun whatCountsAsWaiting() {
        val d = dir(); val db = Db().apply { scanFinal = false }; val f = finishes(d, db)
        val i = f.add("Andrei", "9999002", sendSms = false)!!
        assertEquals(1, f.waitingSaves())                                     // saved here only
        f.sync(); assertEquals(1, f.waitingSaves())                           // the database kept it but can't decide, Google unreachable
        googleOff = false; now += Finishes.GOOGLE_DOWN_MS + 1; f.sync()
        assertEquals(0, f.waitingSaves())                                     // Google's answer: no longer waiting
        assertEquals("ADDED", f.get(i.scanId)!!.scan)
    }

    @Test fun theDatabasesYesOrGooglesNoBothEndTheWait() {
        val d = dir(); val db = Db(); val f = finishes(d, db)
        f.add("Andrei", "9999002", sendSms = false); f.sync()
        assertEquals(0, f.waitingSaves())                                     // 019's final yes
        val d2 = dir(); val f2 = finishes(d2, Db().apply { scanFinal = false })
        googleOff = false; googleSays = "REJECTED"
        f2.add("Andrei", "9999003", sendSms = false); f2.sync()
        assertEquals(0, f2.waitingSaves())                                    // a refusal is a final word too: nothing to wait for
    }

    @Test fun numbersOnlyGoOutAndOnlyWhenTheyChangeOrEveryTwoMinutes() {
        val d = dir(); val db = Db().apply { scanFinal = false }; val f = finishes(d, db)
        f.add("Andrei", "9999002", sendSms = false); f.add("Andrei", "9999004", sendSms = false)
        assertTrue(f.reportWaiting("114", 1))
        val st = db.states.last()
        assertEquals(listOf("114", "3", "false"), listOf(st.getString("version"), st.getString("waiting"), st.getString("signal")))
        assertEquals(setOf("version", "waiting", "held", "signal"), st.keys().asSequence().toSet()); assertEquals("0", st.getString("held"))   // 132: a number of its own
        assertTrue(db.bodies.none { it.contains("9999002") || it.contains("Andrei") })   // no receipt, no name
        assertFalse(f.reportWaiting("114", 1))                                // same count, a moment later: not sent again
        assertTrue(f.reportWaiting("114", 0)); assertEquals("2", db.states.last().getString("waiting"))   // changed: at once
        now += Direct.STATE_EVERY_MS; assertTrue(f.reportWaiting("114", 0))   // still here, every two minutes
        assertEquals(3, db.states.size)
    }

    @Test fun notApprovedOrNoAnswerMeansTriedAgainLater() {
        val d = dir(); val db = Db().apply { mode = "waiting" }; val f = finishes(d, db)
        f.add("Andrei", "9999002", sendSms = false)
        assertFalse(f.reportWaiting("114", 0))
        db.mode = "live"; assertTrue(f.reportWaiting("114", 0))               // approved: sent on the next pass, nothing remembered wrongly
        db.mode = "down"; f.add("Andrei", "9999004", sendSms = false)
        assertFalse(f.reportWaiting("114", 0))
        val tries = db.bodies.size; assertFalse(f.reportWaiting("114", 0)); assertEquals(tries, db.bodies.size)   // a minute's rest
        db.mode = "live"; now += Direct.DOWN_MS + 1
        assertTrue(f.reportWaiting("114", 0)); assertEquals("2", db.states.last().getString("waiting"))
    }

    @Test fun pickupTapsNotYetSentCount() {
        val d = dir(); val db = Db()
        val p = Pickups(d, poster = ::google, reads = direct(d, db), clock = { now })
        p.addOrReuse("9999002", "r-" + "a".repeat(32)); p.addOrReuse("9999003")
        assertEquals(2, p.waitingTaps())
        googleOff = false; p.sync()
        assertEquals(0, p.waitingTaps())                                      // sent (035's switch is off in this made-up database: Google)
    }

    @Test fun theSyncPassReportsAfterSyncing() {
        val d = dir(); val db = Db(); val f = finishes(d, db)
        val p = Pickups(d, poster = ::google, reads = direct(d, db), clock = { now })
        f.add("Andrei", "9999002", sendSms = false); p.addOrReuse("9999003")
        Queues.syncPass(f, p)
        assertEquals("1", db.states.last().getString("waiting"))             // the finish has the database's yes; the tap waits for Google
        assertEquals(BuildConfig.VERSION_NAME, db.states.last().getString("version"))
    }
}
