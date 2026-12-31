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
import java.time.LocalDate
import java.time.ZoneId

/**
 * 135, part 2 (SQL 118, PR #38 8237283612): a finish the shop's database keeps until its receipt or worker arrives, and "already"
 * as a yes. Made-up data; the made-up database answers as 118 does.
 */
class KeptFinishTest {
    @get:Rule val tmp = TemporaryFolder()
    private var now = System.currentTimeMillis()
    private var up = true
    private var final = true
    private var why = "receipt"             // "" = the receipt is there: a scan is taken
    private var loseAnswer = false
    private var sure = true                 // false = stored without a yes (Google's copy is old and a save waits somewhere)
    private var knowsKept = true            // false = the database without 118
    private var already = JSONObject()      // extra words in "already"
    private val stored = mutableSetOf<String>()
    private val scans = mutableListOf<JSONObject>()
    private val texts = mutableListOf<String>()
    private val google = mutableListOf<String>()

    private val wire: (String, JSONObject) -> String = { fn, b ->
        if (!up) throw java.net.ConnectException("the database doesn't answer")
        when (fn) {
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", now).put("snap", "s$now$final").put("final", final).put("paused", false).put("orders", JSONArray()).toString()
            "shop_put_scan" -> { val s = b.getJSONObject("p_scan"); scans += s; val id = s.getString("scanId")
                val r = JSONObject().put("ok", true)
                when {
                    id in stored -> { r.put("result", "already"); already.keys().forEach { r.put(it, already.get(it)) } }
                    why.isEmpty() -> { stored += id; r.put("result", "saved").put("final", sure) }
                    else -> r.put("result", if (knowsKept && s.optBoolean("keeps") && why in setOf("receipt", "another receipt", "shared number", "worker")) "kept" else "google").put("why", why)
                }
                if (loseAnswer) throw java.net.SocketTimeoutException("answer lost")
                r.toString() }
            "shop_ready_request" -> { val q = b.getJSONObject("p_request"); texts += q.getString("requestId")
                JSONObject().put("ok", true).put("requestId", q.getString("requestId")).put("state", "QUEUED").put("reason", "").toString() }
            "shop_report_state" -> JSONObject().put("ok", true).put("number", b.optString("p_number")).put("several", false).put("records", JSONArray()).toString()
            else -> throw java.io.IOException("HTTP 404")
        }
    }
    private fun web(url: String, b: JSONObject): JSONObject { google += b.getString("mode"); return JSONObject().put("ok", true).put("status", "ACCEPTED") }
    private fun open(d: File) = Finishes(d, poster = ::web, clock = { now }, reads = Direct(d, wire = wire, pass = { "a".repeat(64) }, now = { now }))
    private fun dir(heard: Boolean = true) = tmp.newFolder().also { File(it, Direct.FINAL_FILE).writeText(heard.toString()) }
    private fun Finishes.one(id: String) = get(id)!!

    @Test fun aKeptFinishIsSafeShownAndNotCountedAndItsTextGoesOnceWhenItSettles() {
        val d = dir(); val f = open(d); val i = f.add("Ana Test", "9999601", sendSms = true)!!; f.sync()
        assertEquals("receipt", f.one(i.scanId).kept); assertEquals("", f.one(i.scanId).scan)
        assertEquals("not waiting here", 0, f.waitingSaves()); assertEquals("no text about a receipt that isn't there", emptyList<String>(), texts)
        assertEquals("Kept in the shop database · waiting for the receipt · SMS: waiting to send", Finishes.overviewLine(f.one(i.scanId)))
        assertFalse(Finishes.overviewProblem(f.one(i.scanId), now)); assertTrue("nothing for an hour: a mistyped number?", Finishes.overviewProblem(f.one(i.scanId), i.createdMs + Finishes.KEPT_LONG_MS + 1))
        assertTrue(scans.last().getBoolean("keeps")); assertEquals("the text's own id goes along", f.one(i.scanId).smsId, scans.last().getString("readyId"))
        // a restart keeps it; asked again it is still one
        val g = open(d); g.sync(); assertEquals("receipt", g.one(i.scanId).kept); assertEquals(1, scans.map { it.getString("scanId") }.toSet().size)
        // the receipt came and the database settled it, also with Sofia closed
        stored += i.scanId; val h = open(d); h.sync()
        val e = h.one(i.scanId); assertEquals("ADDED", e.scan); assertTrue(e.dbYes); assertEquals("", e.kept); assertEquals(LocalDate.now(ZoneId.of("America/Los_Angeles")).toString(), e.workday)
        assertEquals(listOf(e.smsId), texts.distinct()); assertEquals("QUEUED", e.sms); assertEquals(0, h.waitingSaves())
        val asked = scans.size; h.sync(); assertEquals("never asked again", asked, scans.size); assertEquals(emptyList<String>(), google)
    }

    /** 121 (PR #38 8238390565): chosen after the finish was kept, the text's id goes along with the same finish; still one request. */
    @Test fun aTextChosenLaterGoesAlongWithTheKeptFinish() {
        val f = open(dir()); val i = f.add("Ana Test", "9999612", sendSms = false)!!; f.sync(); assertFalse(scans.last().has("readyId"))
        assertTrue(f.requestSms(i.scanId)); f.sync(i.scanId)
        assertEquals(i.scanId, scans.last().getString("scanId")); assertEquals(f.one(i.scanId).smsId, scans.last().getString("readyId")); assertEquals(emptyList<String>(), texts)
        stored += i.scanId; f.sync(); assertEquals(listOf(f.one(i.scanId).smsId), texts)
    }

    @Test fun aLostYesEndsWithAlreadyAndTheTextGoes() {      // stuck for ever until 132
        why = ""; loseAnswer = true
        val d = dir(); val f = open(d); val i = f.add("Ana Test", "9999602", sendSms = true)!!; f.sync()
        assertEquals("", f.one(i.scanId).scan); assertEquals(1, f.waitingSaves()); assertTrue(i.scanId in stored)
        loseAnswer = false; now += Direct.DOWN_MS + 1; f.sync()
        assertEquals("ADDED", f.one(i.scanId).scan); assertEquals(0, f.waitingSaves()); assertEquals(1, texts.size)
    }

    @Test fun alreadyWithARefusalOrWithoutAYesIsNotAYes() {
        val d = dir(); val f = open(d); val i = f.add("Ana Test", "9999603", sendSms = true)!!; stored += i.scanId
        already = JSONObject().put("confirmed", false); f.sync(); assertEquals("", f.one(i.scanId).scan); assertEquals("yes", f.one(i.scanId).kept)
        already = JSONObject().put("refused", true); f.sync(); assertEquals("", f.one(i.scanId).scan); assertTrue(Finishes.overviewProblem(f.one(i.scanId), now))
        assertEquals(emptyList<String>(), texts)
    }

    @Test fun storedWithoutAYesIsNotCalledAddedAndDoesNotBlockItself() {      // PR #38 8237582952
        why = ""; sure = false; val d = dir(); val f = open(d); val i = f.add("Ana Test", "9999611", sendSms = true)!!; f.sync()
        assertEquals("", f.one(i.scanId).scan); assertEquals("the database has it: not waiting here", 0, f.waitingSaves()); assertEquals(emptyList<String>(), texts)
        assertTrue(Finishes.overviewLine(f.one(i.scanId)).startsWith("Kept in the shop database · waiting to be confirmed"))
        val g = open(d); g.sync(); assertEquals("a bare already isn't its yes", "", g.one(i.scanId).scan)
        already = JSONObject().put("confirmed", true); g.sync(); assertEquals("ADDED", g.one(i.scanId).scan); assertEquals("", g.one(i.scanId).kept); assertEquals(1, texts.size)
    }

    @Test fun aNumberInDoubtAsksForALookAtOnceAndAnUnknownWorkerWaits() {
        for ((w, look) in listOf("another receipt" to true, "shared number" to true, "worker" to false)) {
            why = w; val f = open(dir()); val i = f.add("Ana Test", "9999604", sendSms = false)!!; f.sync()
            assertEquals(w, f.one(i.scanId).kept); assertEquals(w, look, Finishes.overviewProblem(f.one(i.scanId), now)); assertEquals(0, f.waitingSaves())
        }
    }

    @Test fun whatTheDatabaseDoesNotKeepSaysWhyAndIsStillCounted() {
        why = "voided"; val f = open(dir()); val i = f.add("Ana Test", "9999605", sendSms = true)!!; f.sync()
        assertEquals("", f.one(i.scanId).kept); assertEquals(1, f.waitingSaves()); assertTrue(Finishes.overviewLine(f.one(i.scanId)).startsWith("Not in Daily Report · the receipt is voided"))
        assertTrue(Finishes.overviewProblem(f.one(i.scanId), now)); assertEquals(emptyList<String>(), texts)
        why = ""; f.sync(); assertEquals("restored: taken", "ADDED", f.one(i.scanId).scan); assertEquals("", f.one(i.scanId).reason)
        // the database without 118: kept nowhere, so it is counted
        why = "receipt"; knowsKept = false; val g = open(dir()); val k = g.add("Ana Test", "9999606", sendSms = false)!!; g.sync()
        assertEquals(1, g.waitingSaves()); assertEquals("Not in Daily Report · receipt not found", Finishes.overviewLine(g.one(k.scanId)))
    }

    @Test fun keptAndItsDayPassedIsHeldForAPersonWithItsOwnDay() {
        val d = dir(); val f = open(d); val i = f.add("Ana Test", "9999607", sendSms = true)!!; f.sync(); assertEquals("receipt", f.one(i.scanId).kept)
        why = "not today"; f.sync()
        val e = f.one(i.scanId); assertEquals("HELD", e.scan); assertEquals("", e.kept); assertEquals(1, f.pastDayHeldCount()); assertEquals(0, f.waitingSaves()); assertEquals(emptyList<String>(), texts)
    }

    @Test fun settledYesterdayWhileSofiaWasClosedKeepsItsOwnDay() {
        val d = dir(); val made = now - 24 * 3600_000L; val f = open(d); val i = f.add("Ana Test", "9999608", sendSms = false, nowMs = made)!!
        stored += i.scanId; f.sync()
        assertEquals("ADDED", f.one(i.scanId).scan); assertEquals(java.time.Instant.ofEpochMilli(made).atZone(ZoneId.of("America/Los_Angeles")).toLocalDate().toString(), f.one(i.scanId).workday)
    }

    @Test fun beforeTheFinalWordNothingChanges() {
        val f = open(dir(heard = false)); File(tmp.root, "x").writeText("")
        val d = dir(heard = false); File(d, "finish-config.json").writeText("""{"url":"https://example.invalid","secret":"x","workers":["Ana Test"]}""")
        val g = open(d); val i = g.add("Ana Test", "9999609", sendSms = true)!!; g.sync()
        assertFalse(scans.last().has("keeps")); assertFalse(scans.last().has("readyId")); assertEquals("", g.one(i.scanId).kept)
        assertEquals("Google decides", "ACCEPTED", g.one(i.scanId).scan); assertTrue("addScan" in google); assertFalse(f.configured())
    }

    @Test fun theFinalWordTakenBackSendsAKeptFinishToGoogleOnce() {
        val d = dir(); File(d, "finish-config.json").writeText("""{"url":"https://example.invalid","secret":"x","workers":["Ana Test"]}""")
        val f = open(d); val i = f.add("Ana Test", "9999610", sendSms = false)!!; f.sync(); assertEquals("receipt", f.one(i.scanId).kept)
        File(d, Direct.FINAL_FILE).writeText("false"); assertEquals("Google decides again: it waits here", 1, f.waitingSaves())
        f.sync(); assertEquals("ACCEPTED", f.one(i.scanId).scan); assertEquals(1, google.count { it == "addScan" }); assertEquals(0, f.waitingSaves())
    }
}
