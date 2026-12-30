package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 124, the one build for the step 3 night (PR #38 8211930629, 8212274422). Made-up data only. The final word is on, MASTER's
 * pause off; step 3 = the database decides Picked up taps.
 *  1. A finish Google answered while the database was away is asked there again with the same scanId, and counted as waiting.
 *  2. Never Google after the final word, except Pickups' web app while the database says "google decides".
 *  3. A tap is never dropped after 24 hours once the database decides.
 *  4. Active Orders Mac's cure (8212248933): a tap marked "db" goes to Google on the database's own "google decides", only then.
 */
class Step3NightTest {
    @get:Rule val tmp = TemporaryFolder()
    private val TX = "r-" + "a1".repeat(16)
    private val TX2 = "r-" + "b2".repeat(16)
    private var now = System.currentTimeMillis()
    private var databaseUp = true
    private var storedRefused = false                 // a database that says so in its "already" answer
    private var scanWhy = ""                          // "" = takes today's scans; else answers result google with this why
    private var tapMode = "google decides"           // google decides | decides | lost (saved, answer lost) | unknown device
    private val dbScans = mutableMapOf<String, String>()   // scanId -> google answer it was told
    private val stored = mutableSetOf<String>()             // tap op ids the database holds
    private val dbCalls = mutableListOf<String>()
    private val google = mutableListOf<String>()
    private val webState = mutableMapOf<String, String>()
    private val notesSent = mutableListOf<JSONObject>()     // shop_device_notes bodies
    private val wire: (String, JSONObject) -> String = { fn, b ->
        dbCalls += fn
        if (!databaseUp) throw java.net.ConnectException("the database doesn't answer")
        when (fn) {
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", now).put("snap", "s$now").put("final", true).put("paused", false)
                .put("orders", JSONArray()).toString()
            "shop_put_scan" -> { val s = b.getJSONObject("p_scan"); val id = s.getString("scanId")
                // as 108: a stored scanId = already; a new one only on its own day, and only when nothing else refuses it
                if (id in dbScans) { dbScans[id] = s.optString("google"); JSONObject().put("ok", true).put("result", "already").also { if (storedRefused) it.put("refused", true) }.toString() }
                else if (scanWhy.isNotEmpty()) JSONObject().put("ok", true).put("result", "google").put("why", scanWhy).toString()
                else { dbScans[id] = s.optString("google"); JSONObject().put("ok", true).put("result", "saved").put("final", true).toString() } }
            "shop_ready_request" -> JSONObject().put("ok", true).put("requestId", b.getJSONObject("p_request").getString("requestId")).put("state", "QUEUED").put("reason", "").toString()
            "shop_report_state" -> JSONObject().put("ok", true).put("number", b.optString("p_number")).put("several", false).put("records", JSONArray()).toString()
            "shop_pickup_tap" -> { val op = b.getJSONObject("p_tap").getString("opId")
                when {
                    op in stored -> JSONObject().put("ok", true).put("opId", op).put("result", "PICKED_UP").toString()   // 035: stored first
                    tapMode == "google decides" -> JSONObject().put("ok", false).put("error", "google decides").toString()
                    tapMode == "unknown device" -> JSONObject().put("ok", false).put("error", "unknown device").toString()
                    tapMode == "lost" -> { stored += op; throw java.net.SocketTimeoutException("answer lost") }
                    tapMode == "lost unsaved" -> throw java.net.SocketTimeoutException("no answer, nothing saved")
                    else -> { stored += op; JSONObject().put("ok", true).put("opId", op).put("result", if (webState[op] == "APPLIED") "ALREADY" else "PICKED_UP").toString() }
                } }
            "shop_device_notes" -> { notesSent += b; JSONObject().put("ok", true).toString() }
            else -> throw java.io.IOException("HTTP 404")
        }
    }
    private fun web(url: String, b: JSONObject): JSONObject {
        google += b.getString("mode")
        return when (b.getString("mode")) {
            "pickupRequest" -> { webState.putIfAbsent(b.getString("requestId"), "QUEUED"); JSONObject().put("result", "QUEUED") }
            "pickupStatus" -> JSONObject().put("states", JSONObject().also { s -> b.getJSONArray("requestIds").let { a -> for (k in 0 until a.length()) webState[a.getString(k)]?.let { s.put(a.getString(k), it) } } })
            "addScan" -> JSONObject().put("ok", true).put("status", "ACCEPTED").put("txId", TX)
            else -> JSONObject().put("ok", true)
        }
    }
    private fun dir(): File = tmp.newFolder().also {
        val url = "https://script.google.com/macros/s/made-up/exec"
        File(it, "finish-config.json").writeText(JSONObject().put("url", url).put("secret", "x").put("workers", JSONArray().put("Andrei")).toString())
        File(it, "pickup-config.json").writeText(JSONObject().put("url", url).put("secret", "x").toString())
    }
    private fun direct(d: File) = Direct(d, wire = wire, pass = { "a".repeat(64) }, now = { now })
    private fun finishes(d: File) = Finishes(d, poster = ::web, clock = { now }, reads = direct(d))
    private fun pickups(d: File) = Pickups(d, poster = ::web, reads = direct(d), clock = { now })

    /** A tap's time comes from the real clock: make the saved ones older, as after a day. */
    private fun age(d: File, ms: Long) {
        val f = File(d, "pickup-queue.json"); val a = JSONArray(f.readText())
        for (k in 0 until a.length()) a.getJSONObject(k).let { it.put("at", it.getLong("at") - ms) }
        f.writeText(a.toString())
    }

    @Test fun aFinishOnlyGoogleHadIsAskedAtTheDatabaseOnceAfterTheFinalWordAndCountedUntilThen() {
        val d = dir()
        // before the final word (109 says final: false): Google answers ACCEPTED, the database is away at that moment
        File(d, Direct.FINAL_FILE).writeText("false"); databaseUp = false
        val f = finishes(d); val i = f.add("Andrei", "9999401", sendSms = false)!!; f.sync()
        assertEquals("ACCEPTED", f.get(i.scanId)!!.scan); assertFalse(f.get(i.scanId)!!.dbYes); assertTrue(google.contains("addScan"))
        assertEquals("before the final word: as in 120, Google's answer counts", 0, f.waitingSaves())
        // the final word; the database is still away: counted as waiting, nothing to Google
        File(d, Direct.FINAL_FILE).writeText("true"); google.clear(); now += Direct.DOWN_MS + 1
        val g = finishes(d); g.sync()
        assertEquals("waiting while the database lacks it", 1, g.waitingSaves()); assertEquals(emptyList<String>(), google)
        // the database answers: asked with the same scanId and Google's answer, once; its yes ends it
        databaseUp = true; now += Direct.DOWN_MS + 1; val h = finishes(d); h.sync()
        assertEquals("yes", dbScans[i.scanId]); assertTrue(h.get(i.scanId)!!.dbYes); assertEquals("ADDED", h.get(i.scanId)!!.scan)
        assertTrue(ReportConfirmation.validDay(h.get(i.scanId)!!.workday)); assertEquals(0, h.waitingSaves())
        val asked = dbCalls.count { it == "shop_put_scan" }; now += 60_000; finishes(d).sync()
        assertEquals("never asked again", asked, dbCalls.count { it == "shop_put_scan" })
        assertEquals(emptyList<String>(), google)
    }

    private fun googleOnly(d: File): Finishes.Item {
        File(d, Direct.FINAL_FILE).writeText("false"); databaseUp = false
        val f = finishes(d); val i = f.add("Andrei", "9999409", sendSms = false)!!; f.sync()
        assertEquals("ACCEPTED", f.get(i.scanId)!!.scan); File(d, Direct.FINAL_FILE).writeText("true"); databaseUp = true
        google.clear(); now += Direct.DOWN_MS + 1; return i
    }

    @Test fun aFinishTheDatabaseRefusesForGoodIsShownToCheckNotCountedNotAskedAgain() {
        val d = dir(); val i = googleOnly(d); scanWhy = "worker"
        val f = finishes(d); f.sync()
        val got = f.get(i.scanId)!!
        assertFalse(got.dbYes); assertTrue(got.reason, got.reason.startsWith(Finishes.NOT_IN_DATABASE)); assertTrue(got.reason.contains("worker"))
        assertEquals("not waiting", 0, f.waitingSaves())
        val asked = dbCalls.count { it == "shop_put_scan" }; now += 60_000; finishes(d).sync()
        assertEquals("not asked again", asked, dbCalls.count { it == "shop_put_scan" }); assertEquals(emptyList<String>(), google)
    }

    @Test fun aStoredRefusedFinishIsNeverShownAsAdded() {
        val d = dir(); val i = googleOnly(d); dbScans[i.scanId] = "no"; storedRefused = true
        val f = finishes(d); f.sync()
        val got = f.get(i.scanId)!!
        assertFalse(got.dbYes); assertEquals("ACCEPTED", got.scan); assertTrue(got.reason.contains("refused")); assertEquals(0, f.waitingSaves())
    }

    /** 128 (Receipts Cloud 8212927463): an earlier day Google applied (ADDED / ALREADY) is in the database by the copy: closed quietly. */
    @Test fun anEarlierDayGoogleAppliedClosesQuietlyNotShownNotWaiting() {
        for (applied in listOf("ADDED", "ALREADY")) {
            val d = dir(); val i = googleOnly(d)
            val q = File(d, "finish-queue.json"); val a = JSONArray(q.readText())
            for (k in 0 until a.length()) a.getJSONObject(k).let { it.put("scan", applied); it.put("scannedAt", java.time.Instant.parse(it.getString("scannedAt")).minusSeconds(2 * 86400).toString()); it.put("createdMs", it.getLong("createdMs") - 2 * 86400_000L) }
            q.writeText(a.toString())
            val before = dbCalls.count { it == "shop_put_scan" }; val f = finishes(d); f.sync(); f.sync()
            assertEquals("not asked", before, dbCalls.count { it == "shop_put_scan" })
            val got = f.get(i.scanId)!!
            assertEquals(Finishes.CLOSED_EARLIER_DAY, got.reason); assertFalse("never a problem to check", got.reason.startsWith(Finishes.NOT_IN_DATABASE))
            assertEquals(applied, got.scan); assertEquals(0, f.waitingSaves()); assertEquals(emptyList<String>(), google)
        }
    }

    /** 130 (Active Orders Mac 8213990993): a finish made offline before midnight reaches the database after it: "not today". */
    @Test fun aNewFinishTheDatabaseAnswersNotTodayIsHeldWithItsDayNotSendingForEver() {
        val d = dir(); File(d, Direct.FINAL_FILE).writeText("true"); databaseUp = false
        // made the evening before, with no network since
        val made = System.currentTimeMillis() - 86400_000L
        val f = finishes(d); val i = f.add("Andrei", "9999412", sendSms = true, nowMs = made)!!; f.sync()
        assertEquals("kept, waiting", 1, f.waitingSaves()); assertEquals(emptyList<String>(), google)
        val day = java.time.Instant.ofEpochMilli(made).atZone(java.time.ZoneId.of("America/Los_Angeles")).toLocalDate().toString()
        // the next morning the database answers: not its day
        databaseUp = true; scanWhy = "not today"; now += Direct.DOWN_MS + 1; val g = finishes(d); g.sync()
        val got = g.get(i.scanId)!!
        assertEquals("HELD", got.scan); assertEquals(day, got.workday); assertTrue(got.reason.startsWith("PAST_DAY"))
        assertEquals("Not in Daily Report · held for owner review · SMS: held, to check — the finish is held: no text by itself", Finishes.overviewLine(got))
        assertEquals("not waiting", 0, g.waitingSaves()); assertEquals("no ready text by itself", "HELD", got.sms)
        assertFalse(dbCalls.contains("shop_ready_request")); assertEquals("never Google", emptyList<String>(), google)
        val asked = dbCalls.count { it == "shop_put_scan" }; now += 60_000; finishes(d).sync(); finishes(d).sync()
        assertEquals("not asked again", asked, dbCalls.count { it == "shop_put_scan" })
        assertEquals("still shown the day it was held, though made over 24 h ago", "HELD", finishes(d).get(i.scanId)!!.scan)
        // 132: counted for the database, never removed by a clock, until a person has dealt with it
        val k = finishes(d); assertEquals(1, k.pastDayHeldCount())
        assertTrue(k.reportWaiting("132", 0)); val st = notesSent.last()
        assertEquals("1", st.getJSONObject("p_state").getString("held")); assertEquals("0", st.getJSONObject("p_state").getString("waiting"))
        val note = st.getJSONArray("p_notes").getJSONObject(0); assertEquals("past_day_held", note.getString("kind")); assertEquals("1", note.getString("detail"))
        assertFalse("no receipt in the note", note.toString().contains("9999412"))
        val f2 = finishes(d); f2.add("Boris", "9999414", sendSms = false, nowMs = System.currentTimeMillis() - 5 * 86400_000L)   // any save
        assertEquals("five days later still there", "HELD", finishes(d).get(i.scanId)!!.scan)
        val m = finishes(d); assertTrue("a person marks it dealt with", m.dismiss(i.scanId))
        assertNull(m.get(i.scanId)); assertEquals(0, m.pastDayHeldCount()); assertTrue(m.reviewed().toString().contains(i.scanId))
        now += Direct.STATE_EVERY_MS + 1; assertTrue(m.reportWaiting("132", 0)); val st2 = notesSent.last()
        assertEquals("0", st2.getJSONObject("p_state").getString("held")); assertEquals("0", st2.getJSONArray("p_notes").getJSONObject(0).getString("detail"))
        // before the final word (until step 3) the same answer leaves it to Google, as today
        val d2 = dir(); File(d2, Direct.FINAL_FILE).writeText("false"); google.clear()
        val h = finishes(d2); val j = h.add("Andrei", "9999413", sendSms = false)!!; h.sync()
        assertTrue("Google asked before the final word", google.contains("addScan")); assertEquals("ACCEPTED", h.get(j.scanId)!!.scan)
    }

    @Test fun aFinishFromAnEarlierDayIsNotAskedNotCountedShownToCheck() {
        val d = dir(); val i = googleOnly(d)
        // the scan was made two days ago (its time and save time from the real clock, so the saved file is made older)
        val q = File(d, "finish-queue.json"); val a = JSONArray(q.readText())
        for (k in 0 until a.length()) a.getJSONObject(k).let { it.put("scannedAt", java.time.Instant.parse(it.getString("scannedAt")).minusSeconds(2 * 86400).toString()); it.put("createdMs", it.getLong("createdMs") - 2 * 86400_000L) }
        q.writeText(a.toString())
        val before = dbCalls.count { it == "shop_put_scan" }; val f = finishes(d); f.sync()
        assertEquals("the database isn't asked about another day", before, dbCalls.count { it == "shop_put_scan" })
        assertTrue(f.get(i.scanId)!!.reason.contains("not today")); assertEquals(0, f.waitingSaves()); assertEquals(emptyList<String>(), google)
    }

    @Test fun aDbMarkedTapGoesToGoogleOnTheDatabasesOwnGoogleDecidesOnly() {
        val d = dir(); direct(d).orders()
        // step 3 on, both answers lost: 9999402 the database stored, 9999403 it never did. Both are marked "db".
        tapMode = "lost"; pickups(d).let { it.addOrReuse("9999402", TX); it.sync() }
        tapMode = "lost unsaved"; now += Direct.DOWN_MS + 1; pickups(d).let { it.addOrReuse("9999403", TX2); it.sync() }
        assertEquals("db", pickups(d).latest("9999402", TX)!!.via); assertEquals("db", pickups(d).latest("9999403", TX2)!!.via)
        // any other "not saved" keeps "db": never Google as well
        tapMode = "unknown device"; now += Direct.DOWN_MS + 1; pickups(d).sync()
        assertEquals("db", pickups(d).latest("9999403", TX2)!!.via); assertEquals(emptyList<String>(), google)
        // the way back: "google decides". 9999402 is stored, so the database closes it; 9999403 goes to Google, once
        tapMode = "google decides"; now += Direct.DOWN_MS + 1; val r = pickups(d); r.sync()
        assertEquals("APPLIED", r.latest("9999402", TX)!!.status); assertEquals("db", r.latest("9999402", TX)!!.via)
        val t = r.latest("9999403", TX2)!!
        assertEquals("google", t.via); assertTrue(t.sent); assertEquals(1, google.count { it == "pickupRequest" })
        now += 60_000; pickups(d).sync(); assertEquals("never twice", 1, google.count { it == "pickupRequest" })
    }

    /** 126 (found on the emulator): a tap Google has, the database's answer about it lost: it stays Google's and is finished there. */
    @Test fun aTapGoogleHasStaysGooglesWhenTheDatabasesAnswerIsLostAndAStuckOneIsRepaired() {
        val d = dir(); direct(d).orders()
        val p = pickups(d); p.addOrReuse("9999410", TX); p.sync()
        val id = p.latest("9999410", TX)!!.id; assertEquals("google", p.latest("9999410", TX)!!.via); assertTrue(p.latest("9999410", TX)!!.sent)
        tapMode = "lost unsaved"; now += 60_000; pickups(d).sync()
        assertEquals("still Google's", "google", pickups(d).latest("9999410", TX)!!.via)
        webState[id] = "APPLIED"; now += Direct.DOWN_MS + 1; tapMode = "google decides"; pickups(d).sync()
        assertEquals("finished at Google", "APPLIED", pickups(d).latest("9999410", TX)!!.status)
        assertEquals("sent once", 1, google.count { it == "pickupRequest" })
        // one already stuck by 120 (sent, Google's QUEUED, marked "db") is Google's again and finished there
        val d2 = dir(); direct(d2).orders(); val q = pickups(d2); q.addOrReuse("9999411", TX2); q.sync()
        val id2 = q.latest("9999411", TX2)!!.id
        val f = File(d2, "pickup-queue.json"); val a = JSONArray(f.readText()); for (k in 0 until a.length()) a.getJSONObject(k).put("via", "db"); f.writeText(a.toString())
        webState[id2] = "APPLIED"; now += 60_000; pickups(d2).sync()
        assertEquals("google", pickups(d2).latest("9999411", TX2)!!.via); assertEquals("APPLIED", pickups(d2).latest("9999411", TX2)!!.status)
        assertEquals(2, google.count { it == "pickupRequest" })
    }

    @Test fun stepThreeOffOnAndBackNothingLostNothingTwiceGoogleOnlyForPickupsWhileItDecides() {
        val d = dir(); direct(d).orders()
        // off: Google decides; the tap goes to Pickups' web app, nothing else to Google
        val p = pickups(d); p.addOrReuse("9999404", TX); p.sync()
        assertEquals("google", p.latest("9999404", TX)!!.via); assertFalse(Direct.pickupsByDatabase(d))
        // on: the next tap is the database's; the Google one is asked there with its own id, closed
        tapMode = "decides"; now += 60_000; val q = pickups(d); q.addOrReuse("9999405", TX2); q.sync()
        assertTrue(Direct.pickupsByDatabase(d)); assertTrue(Direct.pickupsRestGoogle(d))
        assertEquals("APPLIED", q.latest("9999404", TX)!!.status); assertEquals("APPLIED", q.latest("9999405", TX2)!!.status)
        val g = google.size; now += 60_000; pickups(d).sync(); assertEquals("Google rests for pickups now", g, google.size)
        // back: "google decides" again; Pickups' web app is used again for a new tap
        tapMode = "google decides"; now += 60_000; val r = pickups(d); r.addOrReuse("9999406", TX); r.sync()
        assertFalse(Direct.pickupsByDatabase(d)); assertTrue(r.latest("9999406", TX)!!.sent); assertEquals("google", r.latest("9999406", TX)!!.via)
        assertEquals("each tap to Pickups' web app once", 2, google.count { it == "pickupRequest" })
        assertEquals("only Pickups' web app: $google", emptySet<String>(), google.toSet() - setOf("pickupRequest", "pickupStatus"))
    }

    @Test fun aTapTheDatabaseCouldNotTakeForADayIsSentOnceItDecidesNeverDropped() {
        val d = dir(); direct(d).orders(); databaseUp = false
        val p = pickups(d); p.addOrReuse("9999407", TX); p.sync()            // the database away all day
        assertFalse(p.latest("9999407", TX)!!.sent); age(d, 25 * 3600_000L)
        val set = pickups(d); set.sync()
        assertEquals("set aside by the phone after 24 h, as in 120", "NEEDS_CHECK", set.latest("9999407", TX)!!.status)
        // step 3 on: once the database has decided one tap, the one set aside is sent there and closed
        databaseUp = true; tapMode = "decides"; now = System.currentTimeMillis()
        val q = pickups(d); q.addOrReuse("9999408", TX2); q.sync(); pickups(d).sync()
        val r = pickups(d).latest("9999407", TX)!!
        assertEquals("APPLIED", r.status); assertEquals("db", r.via)
        assertEquals(emptyList<String>(), google)
    }
}
