package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

/** 137: the problem report (remote-support-v1). A made-up database with 033's and 116's rules. */
class ProblemReportTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun at(s: String) = LocalDateTime.parse(s).atZone(ZoneId.of("America/Los_Angeles")).toInstant().toEpochMilli()
    private var clock = at("2026-12-30T15:00"); private var up = true; private var asked = false; private var has116 = true; private var error = ""; private var token: String? = "made-up"
    private var dieAfter = -1; private var events = 1; private var built = 0
    private val parts = linkedMapOf<String, MutableMap<Int, String>>(); private val calls = mutableListOf<String>()
    private fun db(fn: String, b: JSONObject): String {
        calls += fn; if (!up) throw java.net.ConnectException()
        if (fn == "shop_report_asked") { if (!has116) throw java.io.IOException("HTTP 404"); return JSONObject().put("ok", true).put("asked", asked).toString() }
        if (error.isNotEmpty()) return JSONObject().put("ok", false).put("error", error).toString()
        val payload = b.getString("p_payload"); assertEquals(StorageBuilds.sha256(payload.toByteArray()), b.getString("p_hash")); assertTrue(payload.length <= 40000)
        val p = JSONObject(payload); assertEquals(b.getString("p_batch"), p.getString("batch")); assertEquals(b.getInt("p_part"), p.getInt("part"))
        val have = parts.getOrPut(b.getString("p_batch")) { mutableMapOf() }; have[b.getInt("p_part")] = payload
        if (have.size == b.getInt("p_parts")) asked = false
        if (dieAfter > 0 && --dieAfter == 0) { up = false; dieAfter = -1 }
        return JSONObject().put("ok", true).toString()
    }
    private fun report(d: File) = ProblemReport(d, ::db, { token }, { built++
        ProblemReport.snapshot(JSONArray().also { a -> repeat(events) { a.put(JSONObject().put("at", 1).put("stage", "s").put("outcome", "ok").put("ref", "receipt:262097").put("value", 0).put("metrics", JSONObject())) } }, mapOf("waiting_saves" to 2L), 2, clock) },
        "com.tailorshop.counter", 137, "Made Up", { clock })

    @Test fun askedForGoesAtOnceAndOnlyOnce() {
        val r = report(tmp.newFolder()); asked = true
        assertEquals(ProblemReport.Result.SENT, r.pass(false)); assertEquals(1, parts.size); assertFalse(r.pending())
        assertEquals(ProblemReport.Result.NOTHING, r.pass(false)); assertEquals(1, parts.size)
    }
    @Test fun notAskedSendsNothingWhileTheScreenIsOpen() { assertEquals(ProblemReport.Result.NOTHING, report(tmp.newFolder()).pass(false)); assertEquals(listOf("shop_report_asked"), calls) }
    @Test fun aDatabaseWithout116IsAsNotAsked() { has116 = false; val r = report(tmp.newFolder()); assertEquals(ProblemReport.Result.NOTHING, r.pass(false)); assertEquals(ProblemReport.Result.SENT, r.pass(true)) }
    @Test fun theDaysOwnReportGoesOnceAnEveningAlsoBesideAnAskedOne() {
        val d = tmp.newFolder(); clock = at("2026-12-30T19:30"); val r = report(d)
        assertEquals(ProblemReport.Result.SENT, r.pass(true)); assertEquals(ProblemReport.Result.NOTHING, report(d).pass(true))
        clock = at("2026-12-31T18:59"); assertFalse(r.due()); clock = at("2026-12-31T19:00"); assertTrue(r.due())
        assertEquals(ProblemReport.Result.SENT, r.pass(true)); assertEquals(2, parts.size)
    }
    @Test fun aBrokenLineContinuesTheSameReportAfterARestart() {
        val d = tmp.newFolder(); events = 200; asked = true; dieAfter = 2
        assertEquals(ProblemReport.Result.LATER, report(d).pass(false)); assertTrue(report(d).pending())
        up = true; val before = calls.count { it == "shop_device_diagnostics" }
        assertEquals(ProblemReport.Result.SENT, report(d).pass(false)); assertEquals("one report, not two", 1, parts.size); assertEquals(1, built)
        val n = JSONObject(parts.values.first().getValue(0)).getInt("parts"); assertTrue(n > 3); assertEquals(n, parts.values.first().size)
        assertEquals("the parts that arrived aren't sent again", n - 2, calls.count { it == "shop_device_diagnostics" } - before)
    }
    @Test fun aHopelessReportIsDroppedButAWaitingDeviceKeepsIt() {
        val d = tmp.newFolder(); asked = true; error = "waiting for approval"
        assertEquals(ProblemReport.Result.WAITING, report(d).pass(false)); assertTrue(report(d).pending())
        error = "bad hash"; val n = built; report(d).pass(false); assertEquals("dropped; one fresh try, no loop", n + 1, built); assertFalse(report(d).pending())
        token = null; assertEquals(ProblemReport.Result.WAITING, report(d).pass(true))
    }
    @Test fun anUnreadableOrVeryOldWaitingReportNeverBlocks() {
        val d = tmp.newFolder(); File(d, ProblemReport.PENDING).writeText("{half"); asked = true; assertEquals(ProblemReport.Result.SENT, report(d).pass(false))
        asked = true; up = false; report(d).pass(false); up = true; error = "unknown device"; report(d).pass(false); assertTrue(report(d).pending())
        error = ""; clock += ProblemReport.KEEP_MS + 1; assertEquals(ProblemReport.Result.SENT, report(d).pass(false)); assertEquals(2, parts.size)
    }
    @Test fun noReceiptNumberIsInIt() { asked = true; report(tmp.newFolder()).pass(false); val p = parts.values.first().getValue(0); assertFalse(p.contains("262097")); assertFalse(p.contains("receipt:")); assertTrue(p.contains("\"waiting_saves\":2")) }
    /** Settings → Send diagnostics. */
    @Test fun aTapSendsOneNowWithoutBeingAsked() {
        val r = report(tmp.newFolder()); assertEquals(0L, r.lastSent())
        assertEquals(ProblemReport.Result.SENT, r.sendNow()); assertEquals(1, parts.size); assertEquals(clock, r.lastSent()); assertFalse("shop_report_asked" in calls)
        assertEquals(ProblemReport.Result.SENT, r.sendNow()); assertEquals(2, parts.size)
    }
    @Test fun aTapWithoutConnectionOrApprovalNeverSaysSent() {
        val r = report(tmp.newFolder()); up = false; assertEquals(ProblemReport.Result.LATER, r.sendNow()); assertEquals(0L, r.lastSent())
        up = true; assertEquals("what waited, then a fresh one", ProblemReport.Result.SENT, r.sendNow()); assertEquals(2, parts.size)
        val d = report(tmp.newFolder()); token = null; assertEquals(ProblemReport.Result.WAITING, d.sendNow()); assertEquals(0L, d.lastSent())
        val at = { _: Long -> "3:20 AM" }
        assertEquals("Sent 3:20 AM", Diagnostics.words(ProblemReport.Result.SENT, 1, at))
        for (x in listOf(ProblemReport.Result.LATER, ProblemReport.Result.WAITING, ProblemReport.Result.NOTHING, null)) assertFalse(Diagnostics.words(x, 1, at).startsWith("Sent"))
        assertEquals("Not sent yet", Diagnostics.lastLine(0, at)); assertEquals("Last sent 3:20 AM", Diagnostics.lastLine(1, at))
    }
    @Test fun theDatesAreShopTimeAndTheSameWordsAsInEveryProgram() {
        assertEquals("Installed version 143\nInstalled Jan 1, 2027, 4:10 AM", SettingsPage.head("143", java.time.Instant.parse("2027-01-01T12:10:00Z").toEpochMilli()))
    }
}
