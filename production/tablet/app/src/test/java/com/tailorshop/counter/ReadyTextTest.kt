package com.tailorshop.counter

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 111: the ready-text request through a made-up database (proposal PR #38 8178488680) and a fake Reader. No text is sent. */
class ReadyTextTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Db {
        var mode = "live"                       // live | none (404) | lost (times out) | refuse (ok:false)
        var state = "QUEUED"
        var reason = ""
        val rows = mutableMapOf<String, String>() // requestId → state: one row per id, ever
        val asks = mutableListOf<JSONObject>()
        val wire: (String, JSONObject) -> String = wire@{ fn, body ->
            if (fn != "shop_ready_request") return@wire JSONObject().put("ok", true).put("records", org.json.JSONArray()).toString() // report check: no record → the Reader
            val r = body.getJSONObject("p_request"); asks += r
            when (mode) {
                "none" -> throw java.io.IOException("HTTP 404")
                "lost" -> { rows.getOrPut(r.getString("requestId")) { state }; throw java.net.SocketTimeoutException() } // saved, answer lost
                "refuse" -> JSONObject().put("ok", false).put("error", "waiting for approval").toString()
                "odd" -> JSONObject().put("ok", false).put("error", "something else").toString()
                else -> { val id = r.getString("requestId"); val first = id !in rows; rows[id] = state
                    JSONObject().put("ok", true).put("requestId", id).put("state", rows[id]).put("reason", reason).put("first", first).toString() }
            }
        }
    }

    private class Reader {
        val calls = mutableListOf<JSONObject>()
        fun post(url: String, b: JSONObject): JSONObject { calls += b; return when (b.getString("mode")) {
            "addScan" -> JSONObject().put("ok", true).put("scanId", b.getJSONObject("scan").getString("scanId")).put("status", "ADDED").put("receiptId", "r-1").put("workday", "2026-12-29")
            "scanStatus" -> JSONObject().put("ok", true).put("status", "ADDED").put("workday", "2026-12-29")
            "receiptReportStatus" -> JSONObject().put("ok", true).put("records", org.json.JSONArray())
            else -> JSONObject().put("ok", true).put("state", "QUEUED")
        } }
        fun texts() = calls.count { it.getString("mode") == "pickup" }
    }

    private fun dir(): File = tmp.newFolder().also { File(it, "finish-config.json").writeText("{\"url\":\"https://fake.test\",\"secret\":\"x\",\"workers\":[\"Andrei\"]}") }
    private fun finishes(d: File, db: Db, r: Reader, clock: () -> Long = System::currentTimeMillis) =
        Finishes(d, poster = r::post, reads = Direct(d, wire = db.wire, pass = { "a".repeat(64) }, now = clock))

    @Test fun theDatabaseTakesTheRequestAndTheReaderIsNeverAsked() {
        val d = dir(); val db = Db(); val r = Reader()
        val f = finishes(d, db, r)
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync()
        assertEquals("QUEUED", f.get(i.scanId)!!.sms)
        db.state = "SENT"; f.sync()
        assertEquals("SENT", f.get(i.scanId)!!.sms)
        val n = db.asks.size; f.sync(); assertEquals(n, db.asks.size)            // final: never asked again
        assertEquals(0, r.texts())
        assertEquals(1, db.rows.size)                                            // one request, one row
        assertTrue(db.asks.all { it.getString("requestId") == i.smsId && it.getString("source") == "sofia" })
    }

    @Test fun noFunctionYetMeansTheReaderAsToday() {
        val d = dir(); val db = Db().apply { mode = "none" }; val r = Reader()
        val f = finishes(d, db, r)
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync()
        assertEquals(1, r.texts())
        assertEquals("reader", f.get(i.scanId)!!.smsVia)
        db.mode = "live"; f.sync()                                               // the function arrives later: this request stays with the Reader
        assertEquals(1, db.asks.size)
        assertEquals(2, r.texts())
    }

    @Test fun aLostAnswerStaysWithTheDatabaseAndIsNeverSentToTheReader() {
        val d = dir(); val db = Db().apply { mode = "lost" }; val r = Reader()
        var now = 1_000_000L
        val f = finishes(d, db, r) { now }
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync()
        assertEquals("db", f.get(i.scanId)!!.smsVia)
        db.mode = "none"; now += Direct.DOWN_MS; f.sync()                       // even a later 404 doesn't move it to the Reader
        assertEquals(0, r.texts())
        db.mode = "live"; now += Direct.DOWN_MS; f.sync()                       // asked again with the same id: the row it already has
        assertEquals(1, db.rows.size)
        assertEquals("QUEUED", f.get(i.scanId)!!.sms)
        assertEquals(0, r.texts())
    }

    @Test fun aRestartInTheMiddleOfTheCallCountsAsTheDatabase() {
        val d = dir(); val db = Db(); val r = Reader()
        val f = finishes(d, db, r)
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync()
        // What the tablet holds if it stopped after writing "db?" and before the answer: load it as a fresh start.
        val q = File(d, "finish-queue.json"); q.writeText(q.readText().replace("\"smsVia\":\"db\"", "\"smsVia\":\"db?\"").replace("\"sms\":\"QUEUED\"", "\"sms\":\"\""))
        db.mode = "none"
        val g = finishes(d, db, r)
        g.sync()
        assertEquals(0, r.texts())                                               // never the Reader after a call that may have reached the database
        assertEquals("db", g.get(i.scanId)!!.smsVia)
    }

    @Test fun aRefusalBeforeAnyDatabaseCallMeansTheReader() {
        val d = dir(); val db = Db().apply { mode = "refuse" }; val r = Reader()
        val f = finishes(d, db, r)
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync()
        assertEquals("reader", f.get(i.scanId)!!.smsVia)
        assertEquals(1, r.texts())
    }

    @Test fun anyOtherRefusalKeepsTheRequestWithTheDatabase() {
        val d = dir(); val db = Db().apply { mode = "odd" }; val r = Reader()
        val f = finishes(d, db, r)
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync(); f.sync()
        assertEquals("db", f.get(i.scanId)!!.smsVia)
        assertEquals(0, r.texts())
    }

    @Test fun noDatabaseInTheBuildIsTodaysReader() {
        val d = dir(); val r = Reader()
        val f = Finishes(d, poster = r::post)
        f.add("Andrei", "9999002", sendSms = true)!!
        f.sync()
        assertEquals(1, r.texts())
    }

    @Test fun aFinalHoldIsToCheckWithItsReasonAndAWaitIsNot() {
        val d = dir(); val db = Db().apply { reason = "after hours: the server sends it at 8 AM" }; val r = Reader()
        val f = finishes(d, db, r)
        val i = f.add("Andrei", "9999002", sendSms = true)!!
        f.sync()
        val w = f.get(i.scanId)!!
        assertEquals("QUEUED", w.sms)
        assertEquals("SMS: waiting to send — after hours: the server sends it at 8 AM", Finishes.smsText(w, false))
        assertTrue(!(w.sendSms && w.sms in Finishes.SMS_FINAL && w.sms != "SENT"))   // waiting: not a problem
        db.state = "HELD"; db.reason = "held: the phone on this receipt is known to be wrong"; f.sync()
        val h = f.get(i.scanId)!!
        assertEquals("SMS: held, to check — held: the phone on this receipt is known to be wrong", Finishes.smsText(h, false))
        assertTrue(Finishes.overviewProblem(h))                                    // shows up for a person, never disappears
        val n = db.asks.size; f.sync(); assertEquals(n, db.asks.size)            // final: not asked again
        assertEquals("", h.reason)                                                 // the scan's reason is its own
        assertEquals(0, r.texts())
    }

    @Test fun aRequestAlreadyAtTheReaderBefore111StaysThere() {
        val d = dir(); val db = Db(); val r = Reader()
        val i = finishes(d, db, r).add("Andrei", "9999002", sendSms = true)!!
        // saved by 110: asked at the Reader (a state), no route written down
        val file = d.walkTopDown().first { it.isFile && it.readText().contains(i.scanId) }
        file.writeText(file.readText().replace("\"sms\":\"\"", "\"sms\":\"REQUESTED\"").replace("\"smsVia\":\"\"", "\"smsVia\":\"\""))
        val f = finishes(d, db, r)
        assertEquals("REQUESTED", f.get(i.scanId)!!.sms)
        f.sync()
        assertEquals(0, db.asks.size)                                              // never a second sender for it
        assertEquals("reader", f.get(i.scanId)!!.smsVia)
    }

    /** 141: the signal "messages" asks about a waiting text at once, however lately it was asked; with none waiting nothing is asked. */
    @Test fun aTextsSignalAsksAtOnceAndOnlyWhileATextWaits() {
        val d = dir(); val db = Db(); val r = Reader(); var now = System.currentTimeMillis()
        val f = Finishes(d, poster = r::post, clock = { now }, reads = Direct(d, wire = db.wire, pass = { "a".repeat(64) }, now = { now }))
        assertEquals(false, f.askTextsNow())
        val i = f.add("Andrei", "9999002", sendSms = true, nowMs = now)!!
        f.sync(); now += Finishes.FRESH_MS + 1_000; f.sync()
        db.state = "SENT"; now += 5_000; val n = db.asks.size
        f.sync(); assertEquals(n, db.asks.size); assertEquals("QUEUED", f.get(i.scanId)!!.sms)   // asked 5 s ago: an ordinary pass leaves it
        assertTrue(f.askTextsNow()); f.sync()
        assertEquals("SENT", f.get(i.scanId)!!.sms); assertEquals(n + 1, db.asks.size); assertEquals(1, db.rows.size)
        assertEquals(false, f.askTextsNow())
    }

    /** 141: minutes are promised only while the sender really has it, without a reason to wait, and not for ever. */
    @Test fun theLineSaysSendingOnlyForTheFirstMinutes() {
        val at = 1_000_000_000L; val m = 60_000L
        fun line(sms: String, why: String = "", age: Long = m, ru: Boolean = false) = Finishes.smsText(Finishes.Item("s", "Andrei", "1", "", at, sendSms = true, sms = sms, smsWhy = why), ru, at + age)
        for (s in listOf("QUEUED", "REQUESTED", "SENDING")) assertEquals("SMS: sending, can take a few minutes", line(s))
        assertEquals("SMS отправляется, это может занять несколько минут", line("QUEUED", ru = true))
        assertEquals("SMS: waiting to send", line(""))                          // not with the sender yet
        assertEquals("SMS: waiting to send", line("QUEUED", age = 15 * m))      // no longer minutes
        assertEquals("SMS: waiting to send — after hours", line("QUEUED", "after hours"))
        assertEquals("SMS sent", line("SENT")); assertEquals("SMS: not confirmed", line("UNSURE"))
    }
}
