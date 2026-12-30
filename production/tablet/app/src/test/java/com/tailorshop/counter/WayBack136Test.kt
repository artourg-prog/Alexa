package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 136, the way back from 135: a queue 135 left (a finish the database keeps, with its reason) loses nothing. Made-up data. */
class WayBack136Test {
    @get:Rule val tmp = TemporaryFolder()
    private val ID = "0a0a0a0a-0a0a-4a0a-8a0a-0a0a0a0a0a0a"; private val SMS = "0b0b0b0b-0b0b-4b0b-8b0b-0b0b0b0b0b0b"
    private var settled = false; private var extra = JSONObject(); private var lost = false
    private val texts = mutableListOf<String>(); private val google = mutableListOf<String>()
    private val wire: (String, JSONObject) -> String = { fn, b -> when (fn) {
        "shop_put_scan" -> { if (lost) { settled = true; throw java.net.SocketTimeoutException("answer lost") }
            (if (settled) JSONObject().put("ok", true).put("result", "already").also { r -> extra.keys().forEach { r.put(it, extra.get(it)) } }
            else JSONObject().put("ok", true).put("result", "google").put("why", "receipt")).toString() }
        "shop_ready_request" -> b.getJSONObject("p_request").getString("requestId").let { texts += it; JSONObject().put("ok", true).put("requestId", it).put("state", "QUEUED").toString() }
        "shop_report_state" -> JSONObject().put("ok", true).put("records", JSONArray()).toString()
        else -> throw java.io.IOException("HTTP 404") } }
    private var now = System.currentTimeMillis()
    private fun open(d: File) = Finishes(d, poster = { _, b -> google += b.getString("mode"); JSONObject() }, clock = { now }, reads = Direct(d, wire = wire, pass = { "a".repeat(64) }, now = { now }))
    private fun left(): File = tmp.newFolder().also { d ->
        File(d, Direct.FINAL_FILE).writeText("true"); File(d, "finish-config.json").writeText("""{"url":"https://example.invalid","secret":"x","workers":["Ana Test"]}""")
        File(d, "finish-queue.json").writeText(JSONArray().put(JSONObject().put("scanId", ID).put("worker", "Ana Test").put("receipt", "9999701").put("scannedAt", java.time.Instant.ofEpochMilli(now).toString())
            .put("createdMs", now).put("sendSms", true).put("smsId", SMS).put("scan", "").put("dbYes", false).put("kept", "receipt")).toString()) }

    @Test fun aFinish135LeftKeptSettlesOnceAndItsTextGoesOnce() {
        val f = open(left()); f.sync(); assertEquals("still here", "", f.get(ID)!!.scan); assertEquals(1, f.waitingSaves()); assertEquals(0, texts.size)
        settled = true; f.sync(); assertEquals("ADDED", f.get(ID)!!.scan); assertEquals(0, f.waitingSaves()); assertEquals(listOf(SMS), texts); assertTrue(google.isEmpty())
    }
    @Test fun aLostYesEnds() { lost = true; val f = open(left()); f.sync(); assertEquals("", f.get(ID)!!.scan); lost = false; now += Direct.DOWN_MS + 1; f.sync(); assertEquals("ADDED", f.get(ID)!!.scan) }
    @Test fun aRefusedOrUnconfirmedOneIsNotAYes() {
        settled = true; for (e in listOf(JSONObject().put("refused", true), JSONObject().put("confirmed", false))) { extra = e; val f = open(left()); f.sync(); assertEquals("", f.get(ID)!!.scan) }; assertEquals(0, texts.size)
    }
}
