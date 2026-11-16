package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// The viewOrderSeq contract (Pickups-Builder #8, 6911991764): read orderSnapshot first, hide an exact-Txn P, show the list as
// refreshing while it is behind; no snapshot (v38 answers DENIED to the phone key) = the tabs as before. Synthetic data only.
class OrderViewTest {
    @get:Rule val tmp = TemporaryFolder()
    private val a = "r-" + "a".repeat(32); private val b = "r-" + "b".repeat(32); private val c = "r-" + "c".repeat(32)
    private val v1 = "1".repeat(64); private val v2 = "2".repeat(64)

    private fun snap(version: String, orderSeq: Int, viewSeq: Int, vararg picks: Triple<String, Int, String>) = JSONObject()
        .put("result", "OK").put("schema", 1).put("version", version).put("orderSeq", orderSeq).put("viewOrderSeq", viewSeq)
        .put("viewVersion", "7").put("serverNow", 1).put("clear", 0).put("inventory", JSONArray())
        .put("publishedGeneration", 0).put("publishedAt", 0)
        .put("picks", JSONArray().apply { picks.forEach { put(JSONArray().put(it.first).put(it.second).put(it.third).put(0)) } })
    private fun unchanged(version: String, orderSeq: Int, viewSeq: Int) = JSONObject().put("result", "UNCHANGED").put("schema", 1)
        .put("version", version).put("orderSeq", orderSeq).put("viewOrderSeq", viewSeq)

    // Two orders with the same printed number (a reused 26401) and a third order.
    private val tabs = listOf(Order("26401", "S1", "7025550101", "2026-11-01", ready = true, txn = a),
        Order("26401", "S2", "7025550102", "2026-11-02", ready = true, txn = b),
        Order("26402", "S3", "7025550103", "2026-11-02", ready = true, txn = c))
    private val current = ListAge.Status(ListAge.Level.CURRENT, "11-16 9:00")

    @Test fun aRowPickedUpByItsExactTxnIsHiddenAndTheOtherSameNumberRowStays() {
        val v = OrderView.parse(snap(v1, 221, 221, Triple(a, 221, "P")), null)!!
        assertEquals(listOf(b, c), OrderView.visible(tabs, v).map { it.txn })
        assertFalse(OrderView.behind(v)); assertEquals(current, OrderView.age(current, v))
        assertEquals(listOf(b), Lookup.find(Query.Receipt("26401"), OrderView.visible(tabs, v)).map { it.txn })
    }

    @Test fun aStaleReadyAfterCommittedReadsAsRefreshingOnASecondDevice() {
        // Device 2 never tapped: the tabs still show 26401/a Ready, the record has its pickup at seq 222, the tabs reflect 221.
        val v = OrderView.parse(snap(v1, 222, 221, Triple(a, 222, "P")), null)!!
        assertTrue(OrderView.behind(v))
        assertEquals(listOf(b, c), OrderView.visible(tabs, v).map { it.txn })      // hidden even while behind
        val age = OrderView.age(current, v)
        assertEquals(ListAge.Level.UNKNOWN, age.level); assertTrue(age.behind)       // "may be out of date" on every Ready
        assertTrue(ListAge.missText(age).startsWith("The list is refreshing"))      // a miss is unknown, not "check the number"
        // Projection caught up: the same record, the watermark moved: current again; the row stays hidden.
        val caught = OrderView.parse(unchanged(v1, 222, 222), v)!!
        assertFalse(OrderView.behind(caught)); assertEquals(listOf(b, c), OrderView.visible(tabs, caught).map { it.txn })
    }

    @Test fun aPutBackIsBehindUntilProjectedThenShownAgain() {
        val v = OrderView.parse(snap(v2, 230, 225, Triple(a, 230, "R")), null)!!     // put back at 230, tabs at 225
        assertTrue(OrderView.behind(v))
        assertTrue(a in OrderView.visible(tabs, v).map { it.txn })                   // R is never hidden
        assertTrue(ListAge.missText(OrderView.age(current, v)).startsWith("The list is refreshing")) // may not be on the tabs yet
        assertFalse(OrderView.behind(OrderView.parse(snap(v2, 230, 230, Triple(a, 230, "R")), null)))
    }

    @Test fun anUnknownWatermarkIsAlwaysBehind() {
        assertTrue(OrderView.behind(OrderView.parse(snap(v1, 10, -1), null)))
    }

    @Test fun unchangedKeepsThePriorPicksOnlyForTheSameRecord() {
        val v = OrderView.parse(snap(v1, 221, 220, Triple(a, 221, "P")), null)!!
        assertEquals(v.picks, OrderView.parse(unchanged(v1, 221, 221), v)!!.picks)
        assertNull(OrderView.parse(unchanged(v2, 222, 222), v))                      // another record: no picks to trust
        assertNull(OrderView.parse(unchanged(v1, 221, 221), null))
        assertEquals(v1, OrderView.request("x", v).getString("ifVersion"))
        assertFalse(OrderView.request("x", null).has("ifVersion"))
    }

    @Test fun aReplyThatDoesNotCheckOutIsNotUsed() {
        assertNull(OrderView.parse(JSONObject().put("result", "DENIED"), null))     // v38: the phone key may not read it
        assertNull(OrderView.parse(JSONObject().put("result", "FAILED").put("message", "order record unavailable"), null))
        assertNull(OrderView.parse(snap(v1, 221, 221).apply { remove("viewOrderSeq") }, null)) // v38 reader shape: no watermark
        assertNull(OrderView.parse(snap(v1, 221, 221, Triple("26401", 1, "P")), null))         // a receipt number is no Txn
        assertNull(OrderView.parse(snap(v1, 221, 221, Triple(a, 1, "P"), Triple(a, 2, "R")), null)) // the same Txn twice
        assertNull(OrderView.parse(snap(v1, 221, 221, Triple(a, 222, "P")), null))   // newer than the record
        assertNull(OrderView.parse(snap(v1, 221, 221, Triple(a, 1, "X")), null))
        assertNull(OrderView.parse(snap("short", 221, 221), null))
        assertNull(OrderView.parse(snap(v1, 221, -2), null))
        assertNull(OrderView.parse(snap(v1, 221, 221).put("schema", 2), null))
    }

    @Test fun noSnapshotMeansTheTabsAsBefore() {
        assertEquals(tabs, OrderView.visible(tabs, null)); assertEquals(current, OrderView.age(current, null))
        assertFalse(OrderView.picked(null, a)); assertFalse(OrderView.picked(OrderView.parse(snap(v1, 1, 1), null), ""))
    }

    private fun device(answer: (JSONObject) -> JSONObject): Pair<Pickups, MutableList<JSONObject>> {
        val d = tmp.newFolder(); File(d, "pickup-config.json").writeText("{\"url\":\"https://fake.test\",\"secret\":\"x\"}")
        val calls = mutableListOf<JSONObject>()
        return Pickups(d, poster = { _, body -> calls += JSONObject(body.toString()); answer(body) }) to calls
    }

    @Test fun onV38ThePhoneKeyIsRefusedAndTheTabsAreUsedAsBefore() {
        val (p, calls) = device { JSONObject().put("result", "DENIED") }
        assertNull(p.snapshot(null))
        assertEquals(setOf("secret", "mode"), calls.single().keys().asSequence().toSet())
        assertEquals("orderSnapshot", calls.single().getString("mode"))
    }

    @Test fun noNetworkMeansNoSnapshot() {
        val (p, _) = device { throw java.io.IOException("offline") }
        assertNull(p.snapshot(null))
    }

    @Test fun twoDevicesReadTheSameRecordAndHideTheSameTxn() {
        val record = snap(v1, 222, 221, Triple(a, 222, "P"))
        val (one, _) = device { record }; val (two, callsTwo) = device { if (it.has("ifVersion")) unchanged(v1, 222, 222) else record }
        val v1one = one.snapshot(null)!!; val v1two = two.snapshot(null)!!
        assertEquals(OrderView.visible(tabs, v1one), OrderView.visible(tabs, v1two))
        assertTrue(OrderView.behind(v1two))
        val later = two.snapshot(v1two)!!                                            // UNCHANGED: no picks resent
        assertEquals(v1, callsTwo.last().getString("ifVersion")); assertFalse(OrderView.behind(later))
        assertEquals(listOf(b, c), OrderView.visible(tabs, later).map { it.txn })
    }
}
