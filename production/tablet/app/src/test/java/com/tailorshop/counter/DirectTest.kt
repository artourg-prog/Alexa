package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DirectTest {
    private val dir: File = Files.createTempDirectory("direct").toFile()
    private var clock = 1_000_000L
    private val calls = mutableListOf<String>()
    private var approved: String? = "a".repeat(64)
    private var down = false
    private var contact = JSONObject().put("ok", true).put("receipts", JSONArray())
    private var directory = JSONObject().put("ok", false).put("error", "no list")
    private var sentSnap: String? = null
    private var snapNow = "O1"
    private var asOf = 1798588800000L // 2026-12-30 00:00 UTC = Dec 29 4:00 PM shop time
    private fun order(n: String, state: String, phone4: String = "4321", tailor: String = "", collected: Long? = null) = JSONObject()
        .put("tx_id", "r-$n").put("number", n).put("date", "12/20/26").put("tailor", tailor).put("work", "hem").put("state", state)
        .put("customer", "Test $n").put("phone_last4", phone4).put("account", "").put("promised", "2026-12-30 17:00").put("payment", "Due")
        .put("total_cents", 2550).put("day_only", false).put("collected_at", collected ?: JSONObject.NULL)
    private var ordersReply = JSONObject().put("ok", true).put("snap", "O1").put("as_of", asOf).put("orders", JSONArray()
        .put(order("9999001", "NOT_READY")).put(order("9999002", "READY", tailor = "Anna"))
        .put(order("9999003", "COLLECTED", collected = asOf - 3_600_000L)).put(JSONObject().put("tx_id", "r-del").put("number", "9999004").put("state", "DELETED")))
    private var report = JSONObject().put("ok", true).put("number", "9999002").put("several", false).put("records", JSONArray()
        .put(JSONObject().put("date", "2026-12-28").put("worker", "Anna").put("receiptId", "r-9999002").put("savedAt", "2026-12-28T20:00:00Z")))
    private var reportTx = ""

    private fun db() = Direct(dir, wire = { fn, body ->
        calls += fn
        if (down) throw Exception("unreachable")
        assertEquals(approved, body.getString("p_token"))
        when (fn) {
            "shop_ready_contact" -> contact.toString()
            "shop_directory" -> directory.toString()
            "shop_sofia_orders" -> { sentSnap = if (body.has("p_if_snap")) body.getString("p_if_snap") else null
                if (sentSnap != null && sentSnap == snapNow) JSONObject().put("ok", true).put("unchanged", true).put("snap", snapNow).put("as_of", asOf).toString()
                else ordersReply.toString() }
            "shop_report_state" -> { reportTx = if (body.has("p_tx")) body.getString("p_tx") else ""; report.toString() }
            else -> error(fn)
        }
    }, pass = { approved }, now = { clock })

    private fun receipt(tx: String, voided: Boolean = false) = JSONObject().put("tx_id", tx).put("number", "26490").put("voided", voided)
    private fun answer(vararg r: JSONObject) = JSONObject().put("ok", true).put("receipts", JSONArray().apply { r.forEach { put(it) } })

    private fun readerFinishes(direct: Direct, readerTx: String = "r-reader", log: MutableList<String> = mutableListOf()): Finishes {
        File(dir, "finish-config.json").writeText(JSONObject().put("url", "https://example.invalid/exec").put("secret", "0".repeat(64))
            .put("workers", JSONArray().put("Config Worker")).toString())
        return Finishes(dir, poster = { _, body -> log += body.getString("mode")
            JSONObject().put("ok", true).put("identity", Finishes.IDENTITY).put("receipts", JSONArray().put(JSONObject().put("txId", readerTx))) },
            reads = direct)
    }

    @Test fun oneLiveReceiptBindsItsTxn() {
        contact = answer(receipt("r-1"))
        assertEquals(Finishes.Resolution(true, "r-1"), db().resolve("26-490"))
    }

    @Test fun twoLiveOrOnlyVoidedLeaveItUnboundAndAVoidedOneNeverCounts() {
        contact = answer(receipt("r-1"), receipt("r-2"))
        assertEquals(Finishes.Resolution(true, ""), db().resolve("26490"))
        contact = answer(receipt("r-1"), receipt("r-2", voided = true))
        assertEquals(Finishes.Resolution(true, "r-1"), db().resolve("26490"))
        contact = answer(receipt("r-3", voided = true))
        assertEquals(Finishes.Resolution(true, ""), db().resolve("26490"))
    }

    /** Review 8177486688: MASTER holds receipts the database doesn't (paper, October). No row at all → the Reader binds it. */
    @Test fun noRowInTheDatabaseLetsTheReaderDecide() {
        contact = answer()
        assertNull(db().resolve("26490"))
        val log = mutableListOf<String>()
        assertEquals("r-paper", readerFinishes(db(), "r-paper", log).resolve("26490").txId)
        assertEquals(listOf("findReceipt"), log)
    }

    @Test fun notApprovedRefusedOrOffMeansAskTheReader() {
        approved = null
        assertNull(db().resolve("26490"))
        assertEquals(emptyList<String>(), calls)              // no pass: the database isn't asked
        approved = "b".repeat(64)
        contact = JSONObject().put("ok", false).put("error", "waiting for approval")
        assertNull(db().resolve("26490"))
        assertFalse(Direct(dir).on())                         // no address in the build: off
        assertNull(Direct(dir).resolve("26490"))
    }

    @Test fun anUnreachableDatabaseIsSkippedForAMinute() {
        val d = db()
        down = true
        assertNull(d.resolve("26490"))
        val tried = calls.size
        down = false
        assertNull(d.resolve("26490"))
        assertEquals(tried, calls.size)                       // straight to Google, no second wait
        clock += Direct.DOWN_MS
        contact = answer(receipt("r-9"))
        assertEquals("r-9", d.resolve("26490")!!.txId)
    }

    @Test fun workersComeFromAWholeListOnlyAndSurviveARestart() {
        val d = db()
        d.refreshDirectory()
        assertEquals(emptyList<String>(), d.cachedWorkers())   // "no list": nothing replaces the config
        clock += Direct.DIRECTORY_EVERY_MS
        directory = JSONObject().put("ok", true).put("as_of", 1).put("workers", JSONArray().put(" Anna ").put("Boris").put("Anna"))
            .put("accounts", JSONArray())
        d.refreshDirectory()
        assertEquals(listOf("Anna", "Boris"), Direct(dir).cachedWorkers())
        clock += Direct.DIRECTORY_EVERY_MS
        directory = JSONObject().put("ok", true).put("workers", JSONArray())
        d.refreshDirectory()
        assertEquals(listOf("Anna", "Boris"), d.cachedWorkers()) // an empty list never replaces a good one
    }

    @Test fun finishesUseTheDatabaseFirstAndTheReaderAfter() {
        val log = mutableListOf<String>()
        contact = answer(receipt("r-db"))
        val f = readerFinishes(db(), log = log)
        assertEquals("r-db", f.resolve("26490").txId)
        assertEquals(emptyList<String>(), log)
        down = true
        assertEquals("r-reader", readerFinishes(db(), log = log).resolve("26490").txId)
        assertEquals(listOf("findReceipt"), log)
        assertEquals(listOf("Config Worker"), f.workers())
        down = false
        directory = JSONObject().put("ok", true).put("workers", JSONArray().put("Db Worker")).put("accounts", JSONArray())
        f.refreshDirectory()
        assertEquals(listOf("Db Worker"), f.workers())
    }

    @Test fun ordersBecomeTheSameTabsGoogleGave() {
        val l = db().orders()!!
        val orders = Lookup.parseOrders(l.rows)
        assertEquals(listOf("9999001", "9999002"), orders.map { it.receipt })          // picked up and deleted are not in All Receipts
        assertEquals(listOf(false, true), orders.map { it.ready })
        assertEquals("$25.50", orders[0].due)
        assertEquals("r-9999002", orders[1].txn)
        val index = OrderIndex.parse(l.index!!)
        assertEquals(listOf("9999001", "9999002", "9999003"), index.map { it.receipt })  // deleted is on neither
        assertEquals(OrderIndex.State.COLLECTED, index[2].state)
        assertEquals("2026-12-29 15:00", index[2].collectedAt)
        assertEquals(3, OrderIndex.find("4321", index).size)
        assertEquals(2, Lookup.find(Query.Last4("4321"), orders).size)
        assertEquals("…4321", Lookup.find(Query.Last4("4321"), orders)[0].phone)
        val age = ListAge.of(l.sync, java.time.ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(asOf + 60_000), java.time.ZoneId.of("America/Los_Angeles")))
        assertEquals(ListAge.Level.CURRENT, age.level)
    }

    @Test fun anUnchangedListIsNotSentAgain() {
        val d = db()
        val first = d.orders()!!
        assertNull(sentSnap)
        val again = d.orders()!!
        assertEquals("O1", sentSnap)
        assertEquals(first.rows, again.rows)
        assertEquals(first.index, again.index)
    }

    @Test fun noWholeListMeansGoogle() {
        ordersReply = JSONObject().put("ok", false).put("error", "no copy")
        assertNull(db().orders())
        approved = null
        assertNull(db().orders())
        approved = "a".repeat(64); down = true
        val d = db()
        assertNull(d.orders())
        down = false
        assertNull(d.orders())                                                       // skipped for a minute after a failure
    }

    @Test fun reportStateHasTheReadersShapeAndTheReaderStaysTheFallback() {
        val r = db().reportState("9999002", "r-9999002")!!
        assertEquals("r-9999002", reportTx)
        assertEquals("savedReports", r.getString("source"))
        assertEquals("In saved reports: Anna, 2026-12-28.", ReportStatus.reply(ReportStatus.Request("9999002", null), r, false))
        val log = mutableListOf<String>()
        report = JSONObject().put("ok", false).put("error", "no copy")
        val f = readerFinishes(db(), log = log)
        f.reportStatus("9999002")
        assertEquals(listOf("receiptReportStatus"), log)
    }

    /** Review 8178241042: October's reports aren't in the database, so "no record" there goes to the Reader. */
    @Test fun noReportRecordInTheDatabaseLetsTheReaderDecide() {
        report = JSONObject().put("ok", true).put("number", "9999002").put("several", false).put("records", JSONArray())
        assertNull(db().reportState("9999002"))
        val log = mutableListOf<String>()
        readerFinishes(db(), log = log).reportStatus("9999002")
        assertEquals(listOf("receiptReportStatus"), log)
    }

    @Test fun aFullNumberFindsAnOrderKnownByItsLastFourDigits() {
        val orders = Lookup.parseOrders(db().orders()!!.rows)
        assertEquals(2, Lookup.find(Query.FullPhone("7025554321"), orders).size)
        assertEquals(0, Lookup.find(Query.FullPhone("7025551234"), orders).size)
    }
}
