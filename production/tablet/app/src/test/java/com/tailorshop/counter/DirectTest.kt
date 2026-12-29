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

    private fun db() = Direct(dir, wire = { fn, body ->
        calls += fn
        if (down) throw Exception("unreachable")
        assertEquals(approved, body.getString("p_token"))
        when (fn) {
            "shop_ready_contact" -> contact.toString()
            "shop_directory" -> directory.toString()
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
}
