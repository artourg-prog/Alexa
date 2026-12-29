package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DirectTest {
    private val dir: File = Files.createTempDirectory("direct").toFile()
    private var clock = 1_000_000L
    private val calls = mutableListOf<String>()
    private var state = "APPROVED"
    private var down = false
    private var contact = JSONObject().put("ok", true).put("receipts", JSONArray())
    private var directory = JSONObject().put("ok", false).put("error", "no list")

    private fun db() = Direct(dir, wire = { fn, body ->
        calls += fn
        if (down) throw Exception("unreachable")
        when (fn) {
            "shop_device_ask" -> { assertEquals(Direct.DEVICE_NAME, body.getString("p_name")); "\"$state\"" }
            "shop_ready_contact" -> { assertTrue(body.getString("p_token").matches(Regex("[0-9a-f]{64}"))); contact.toString() }
            "shop_directory" -> directory.toString()
            else -> error(fn)
        }
    }, now = { clock })

    private fun receipt(tx: String, voided: Boolean = false) = JSONObject().put("tx_id", tx).put("number", "26490").put("voided", voided)

    @Test fun oneLiveReceiptBindsItsTxn() {
        contact = JSONObject().put("ok", true).put("receipts", JSONArray().put(receipt("r-1")))
        assertEquals(Finishes.Resolution(true, "r-1"), db().resolve("26-490"))
    }

    @Test fun twoLiveOrNoneLeaveItUnboundAndAVoidedOneNeverCounts() {
        contact = JSONObject().put("ok", true).put("receipts", JSONArray().put(receipt("r-1")).put(receipt("r-2")))
        assertEquals(Finishes.Resolution(true, ""), db().resolve("26490"))
        contact = JSONObject().put("ok", true).put("receipts", JSONArray().put(receipt("r-1")).put(receipt("r-2", voided = true)))
        assertEquals(Finishes.Resolution(true, "r-1"), db().resolve("26490"))
        contact = JSONObject().put("ok", true).put("receipts", JSONArray())
        assertEquals(Finishes.Resolution(true, ""), db().resolve("26490"))
    }

    @Test fun notApprovedRefusedOrOffMeansAskTheReader() {
        state = "WAITING"
        val d = db()
        assertNull(d.resolve("26490"))
        assertNull(d.resolve("26490"))                       // asked once, not again within the minute
        assertEquals(listOf("shop_device_ask"), calls)
        clock += Direct.ASK_AGAIN_MS; state = "APPROVED"
        contact = JSONObject().put("ok", false).put("error", "waiting for approval")
        assertNull(d.resolve("26490"))
        assertFalse(Direct(dir).on())                         // no direct-config.json: off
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
        contact = JSONObject().put("ok", true).put("receipts", JSONArray().put(receipt("r-9")))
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
        File(dir, "finish-config.json").writeText(JSONObject().put("url", "https://example.invalid/exec").put("secret", "0".repeat(64))
            .put("workers", JSONArray().put("Config Worker")).toString())
        val reader = mutableListOf<String>()
        val poster: (String, JSONObject) -> JSONObject = { _, body ->
            reader += body.getString("mode")
            JSONObject().put("ok", true).put("identity", Finishes.IDENTITY).put("receipts", JSONArray().put(JSONObject().put("txId", "r-reader")))
        }
        contact = JSONObject().put("ok", true).put("receipts", JSONArray().put(receipt("r-db")))
        val f = Finishes(dir, poster = poster, direct = db())
        assertEquals("r-db", f.resolve("26490").txId)
        assertEquals(emptyList<String>(), reader)
        down = true
        assertEquals("r-reader", Finishes(dir, poster = poster, direct = db()).resolve("26490").txId)
        assertEquals(listOf("findReceipt"), reader)
        assertEquals(listOf("Config Worker"), f.workers())
        down = false; clock += Direct.DOWN_MS
        directory = JSONObject().put("ok", true).put("workers", JSONArray().put("Db Worker")).put("accounts", JSONArray())
        f.refreshDirectory()
        assertEquals(listOf("Db Worker"), f.workers())
    }
}
