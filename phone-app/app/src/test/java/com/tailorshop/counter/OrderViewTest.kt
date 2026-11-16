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

// The snapshot contract (Pickups-Builder #8, 6911991764 + 6912260466): read orderSnapshot first; an exact-Txn P is hidden only
// with the same [txn, actionSeq] in `settled` (MASTER read back), otherwise it is "Updating…"; the list is refreshing while
// behind; no snapshot (v38 answers DENIED to the phone key) = the tabs as before. Synthetic data only.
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
    private fun JSONObject.settled(vararg pairs: Pair<String, Int>) =
        put("settled", JSONArray().apply { pairs.forEach { put(JSONArray().put(it.first).put(it.second)) } })

    // Two orders with the same printed number (a reused 26401) and a third order.
    private val tabs = listOf(Order("26401", "S1", "7025550101", "2026-11-01", ready = true, txn = a),
        Order("26401", "S2", "7025550102", "2026-11-02", ready = true, txn = b),
        Order("26402", "S3", "7025550103", "2026-11-02", ready = true, txn = c))
    private val current = ListAge.Status(ListAge.Level.CURRENT, "11-16 9:00")

    @Test fun aRowPickedUpAndReadBackByItsExactTxnIsHiddenAndTheOtherSameNumberRowStays() {
        val v = OrderView.parse(snap(v1, 221, 221, Triple(a, 221, "P")).settled(a to 221), null)!!
        assertTrue(OrderView.issued(v, a)); assertFalse(OrderView.pending(v, a))
        assertFalse(OrderView.picked(v, b)); assertFalse(OrderView.pending(v, b))
        assertEquals(listOf(b, c), OrderView.visible(tabs, v).map { it.txn })
        assertFalse(OrderView.behind(v)); assertEquals(current, OrderView.age(current, v))
        assertEquals(listOf(b), Lookup.find(Query.Receipt("26401"), OrderView.visible(tabs, v)).map { it.txn })
    }

    @Test fun aStaleReadyAfterCommittedReadsAsRefreshingOnASecondDevice() {
        // Device 2 never tapped: the tabs still show 26401/a Ready, the record has its pickup at seq 222, the tabs reflect 221.
        val v = OrderView.parse(snap(v1, 222, 221, Triple(a, 222, "P")).settled(a to 222), null)!!
        assertTrue(OrderView.behind(v))
        assertEquals(listOf(b, c), OrderView.visible(tabs, v).map { it.txn })      // read back: hidden even while behind
        val age = OrderView.age(current, v)
        assertEquals(ListAge.Level.UNKNOWN, age.level); assertTrue(age.behind)       // "may be out of date" on every Ready
        assertTrue(ListAge.missText(age).startsWith("The list is refreshing"))      // a miss is unknown, not "check the number"
        // Projection caught up: the same record, the watermark moved: current again; the row stays hidden.
        val caught = OrderView.parse(unchanged(v1, 222, 222).settled(a to 222), v)!!
        assertFalse(OrderView.behind(caught)); assertEquals(listOf(b, c), OrderView.visible(tabs, caught).map { it.txn })
    }

    @Test fun aPutBackIsBehindUntilProjectedThenShownAgain() {
        val v = OrderView.parse(snap(v2, 230, 225, Triple(a, 230, "R")), null)!!     // put back at 230, tabs at 225
        assertTrue(OrderView.behind(v))
        assertTrue(a in OrderView.visible(tabs, v).map { it.txn })                   // R is never hidden
        assertTrue(ListAge.missText(OrderView.age(current, v)).startsWith("The list is refreshing")) // may not be on the tabs yet
        assertFalse(OrderView.behind(OrderView.parse(snap(v2, 230, 230, Triple(a, 230, "R")), null)))
    }

    // 6912142150: a P is intent, not MASTER. Without the matching proof it is "Updating…", never hidden and never Ready.
    @Test fun aRecordedPickupWithoutReadBackIsUpdatingNotHiddenOnASecondScreen() {
        for (reply in listOf(snap(v1, 222, 222, Triple(a, 222, "P")),                       // settled absent = no proof
                             snap(v1, 222, 222, Triple(a, 222, "P")).settled(),              // empty: write failed / no row
                             snap(v1, 222, 222, Triple(a, 222, "P")).settled(c to 5))) {     // proof for another Txn
            val v = OrderView.parse(reply, null)!!
            assertTrue(OrderView.pending(v, a)); assertFalse(OrderView.issued(v, a))
            assertTrue(a in OrderView.visible(tabs, v).map { it.txn })               // kept on screen (as Updating…)
            assertFalse(OrderView.pending(v, b))                                     // the other 26401 is untouched
        }
        assertEquals("Updating…", OrderView.UPDATING)
    }

    @Test fun proofMustBeForTheSameActionNotAnOlderPickupOrANewerPutBack() {
        // P at 240 after a Put back; settled still holds the first pickup's 222: no proof for this action.
        assertTrue(OrderView.pending(OrderView.parse(snap(v1, 240, 240, Triple(a, 240, "P")).settled(a to 222), null), a))
        // Proof read for a newer action than this P (interleaved reads): still not this P's proof.
        assertTrue(OrderView.pending(OrderView.parse(snap(v1, 250, 250, Triple(a, 240, "P")).settled(a to 250), null), a))
        // Put back R at 230, read back: never hidden, never pending.
        val r = OrderView.parse(snap(v1, 230, 230, Triple(a, 230, "R")).settled(a to 230), null)!!
        assertFalse(OrderView.issued(r, a)); assertFalse(OrderView.pending(r, a)); assertTrue(a in OrderView.visible(tabs, r).map { it.txn })
    }

    @Test fun putBackSetsAndClearsTheHiddenRow() {
        val picked = OrderView.parse(snap(v1, 222, 222, Triple(a, 222, "P")).settled(a to 222), null)!!
        assertFalse(a in OrderView.visible(tabs, picked).map { it.txn })
        val putBack = OrderView.parse(snap(v2, 230, 222, Triple(a, 230, "R")).settled(a to 222), picked)!! // stale proof of the P
        assertTrue(a in OrderView.visible(tabs, putBack).map { it.txn }); assertTrue(OrderView.behind(putBack))
        val again = OrderView.parse(snap("3".repeat(64), 240, 240, Triple(a, 240, "P")).settled(a to 240), putBack)!!
        assertFalse(a in OrderView.visible(tabs, again).map { it.txn })
    }

    @Test fun unchangedReplacesTheProofAndAbsentMeansNone() {
        // The version hashes the picks, not the proof: a read-back arrives in UNCHANGED, and a lost proof must not linger.
        val v = OrderView.parse(snap(v1, 222, 222, Triple(a, 222, "P")), null)!!
        assertTrue(OrderView.pending(v, a))
        val proven = OrderView.parse(unchanged(v1, 222, 222).settled(a to 222), v)!!
        assertEquals(v.version, proven.version); assertTrue(OrderView.issued(proven, a))
        assertTrue(OrderView.pending(OrderView.parse(unchanged(v1, 222, 222), proven), a))       // absent: no proof any more
        assertTrue(OrderView.pending(OrderView.parse(unchanged(v1, 222, 222).settled(), proven), a))
    }

    @Test fun aMalformedProofMeansTheReplyIsNotUsed() {
        val base = { snap(v1, 222, 222, Triple(a, 222, "P")) }
        assertNull(OrderView.parse(base().put("settled", "x"), null))
        assertNull(OrderView.parse(base().put("settled", JSONArray().put(JSONArray().put(a))), null))
        assertNull(OrderView.parse(base().settled("26401" to 1), null))                           // a receipt number
        assertNull(OrderView.parse(base().settled(a to 1, a to 2), null))                          // the same Txn twice
        assertNull(OrderView.parse(base().settled(a to 223), null))                                // newer than the record
        assertNull(OrderView.parse(base().settled(a to 0), null))
        assertNull(OrderView.parse(unchanged(v1, 222, 222).put("settled", JSONArray().put(JSONArray().put(a).put(1.5))), OrderView.parse(base(), null)))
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

    private fun answer(r: OrderView.Read) = (r as OrderView.Read.Answer).view

    @Test fun onV38ThePhoneKeyIsRefusedAndTheTabsAreUsedAsBefore() {
        val (p, calls) = device { JSONObject().put("result", "DENIED") }
        assertEquals(OrderView.Read.Unsupported, p.snapshot(null))
        assertEquals(setOf("secret", "mode"), calls.single().keys().asSequence().toSet())
        assertEquals("orderSnapshot", calls.single().getString("mode"))
        val t = OrderView.Tracker(File(tmp.newFolder(), "seen"))
        assertNull(t.apply(p.snapshot(null)))                                       // never answered here: legacy tabs
        assertEquals(tabs, OrderView.visible(tabs, t.view)); assertEquals(current, OrderView.age(current, t.view))
    }

    @Test fun failuresAndBadRepliesAreReadFailures() {
        assertEquals(OrderView.Read.Failed, device { throw java.io.IOException("offline") }.first.snapshot(null))
        assertEquals(OrderView.Read.Failed, device { JSONObject().put("result", "BUSY").put("retry", true) }.first.snapshot(null))
        assertEquals(OrderView.Read.Failed, device { JSONObject().put("result", "FAILED") }.first.snapshot(null))
        assertEquals(OrderView.Read.Failed, device { snap(v1, 1, 1).put("settled", "x") }.first.snapshot(null))
    }

    // 6912364592: valid P read -> timeout / malformed -> legacy tabs still stale -> recovered with an R.
    @Test fun aFailedReadAfterAGoodOneKeepsThePriorPickupAsUpdatingAndTheListUnknown() {
        val seen = File(tmp.newFolder(), "seen")
        var reply: () -> JSONObject = { snap(v1, 222, 222, Triple(a, 222, "P")).settled(a to 222) }
        val (p, calls) = device { reply() }
        val t = OrderView.Tracker(seen)
        t.apply(p.snapshot(t.view))
        assertFalse(a in OrderView.visible(tabs, t.view).map { it.txn }); assertFalse(OrderView.behind(t.view)) // proven: hidden
        for (bad in listOf<() -> JSONObject>({ throw java.io.IOException("timeout") }, { snap(v1, 222, 222).put("schema", 9) },
                                             { JSONObject().put("result", "DENIED") })) {
            reply = bad; t.apply(p.snapshot(t.view))
            // The tabs still show 26401/a Ready: never Ready from the old proof. It is Updating…, the list unknown.
            assertTrue(t.view!!.stale); assertTrue(OrderView.behind(t.view))
            assertTrue(OrderView.pending(t.view, a)); assertFalse(OrderView.issued(t.view, a))
            assertTrue(a in OrderView.visible(tabs, t.view).map { it.txn })
            assertFalse(OrderView.pending(t.view, b))                               // the other 26401 is not touched
            assertTrue(ListAge.missText(OrderView.age(current, t.view)).startsWith("The list is refreshing"))
        }
        assertEquals(v1, calls.last().getString("ifVersion"))                       // the prior version is still offered
        // Recovered: a Put back (R) since; the row is a normal row again once projected.
        reply = { snap(v2, 230, 230, Triple(a, 230, "R")).settled(a to 230) }
        t.apply(p.snapshot(t.view))
        assertFalse(t.view!!.stale); assertFalse(OrderView.behind(t.view)); assertFalse(OrderView.pending(t.view, a))
        assertTrue(a in OrderView.visible(tabs, t.view).map { it.txn }); assertEquals(current, OrderView.age(current, t.view))
    }

    @Test fun anUnchangedAfterAFailureRestoresTheSameRecordWithItsNewProof() {
        var reply: () -> JSONObject = { snap(v1, 222, 222, Triple(a, 222, "P")) }
        val (p, _) = device { reply() }; val t = OrderView.Tracker(null)
        t.apply(p.snapshot(t.view)); reply = { throw java.io.IOException("timeout") }; t.apply(p.snapshot(t.view))
        reply = { unchanged(v1, 222, 222).settled(a to 222) }; t.apply(p.snapshot(t.view))
        assertFalse(t.view!!.stale); assertTrue(OrderView.issued(t.view, a))
    }

    @Test fun aRestartDuringAnOutageStaysUnknownOnceTheEndpointHasAnswered() {
        val seen = File(tmp.newFolder(), "seen")
        OrderView.Tracker(seen).apply(OrderView.Read.Answer(OrderView.parse(snap(v1, 1, 1), null)!!))
        val afterRestart = OrderView.Tracker(seen)                                  // no view in memory
        assertTrue(afterRestart.seen)
        val v = afterRestart.apply(OrderView.Read.Failed)!!
        assertTrue(v.stale); assertTrue(OrderView.behind(v)); assertEquals(tabs, OrderView.visible(tabs, v))
        assertTrue(OrderView.age(current, v).behind)
        assertFalse(OrderView.request("x", v).has("ifVersion"))                     // no version to offer
    }

    // Overlapping reads (6912690362 / 6912708280), through the real Tracker: a newer Put back, then an older P with proof
    // arriving late, must leave the row visible.
    private val pickedOld get() = OrderView.Read.Answer(OrderView.parse(snap(v1, 222, 222, Triple(a, 222, "P")).settled(a to 222), null)!!)
    private val putBackNew get() = OrderView.Read.Answer(OrderView.parse(snap(v2, 230, 230, Triple(a, 230, "R")).settled(), null)!!)

    @Test fun aLateOlderAnswerNeverUndoesANewerPutBack() {
        val t = OrderView.Tracker(null)
        val older = t.begin(); val newer = t.begin()                               // the P read started first
        t.apply(putBackNew, newer)
        t.apply(pickedOld, older)                                                   // ...and answered last
        assertTrue(a in OrderView.visible(tabs, t.view).map { it.txn }); assertEquals(230L, t.view!!.orderSeq)
        assertFalse(OrderView.pending(t.view, a))
    }

    @Test fun aNewerStartedReadOfAnOlderRecordIsAlsoDropped() {
        val t = OrderView.Tracker(null)
        t.apply(putBackNew, t.begin())
        t.apply(pickedOld, t.begin())                                               // started later, but the record is older
        assertEquals(230L, t.view!!.orderSeq); assertTrue(a in OrderView.visible(tabs, t.view).map { it.txn })
        // The same record with newer proof (same orderSeq) is taken: proof can change without a new seq.
        t.apply(OrderView.Read.Answer(OrderView.parse(snap(v2, 230, 230, Triple(a, 230, "R")).settled(a to 230), null)!!), t.begin())
        assertEquals(mapOf(a to 230L), t.view!!.settled)
    }

    @Test fun aLateFailureNeverDegradesANewerGoodView() {
        val t = OrderView.Tracker(null)
        val older = t.begin(); t.apply(putBackNew, t.begin())
        t.apply(OrderView.Read.Failed, older)                                       // the older read timed out after
        assertFalse(t.view!!.stale); assertFalse(OrderView.behind(t.view))
    }

    @Test fun staleRecoveryNeverTakesAnOlderRecord() {
        val t = OrderView.Tracker(null)
        t.apply(putBackNew, t.begin()); t.apply(OrderView.Read.Failed, t.begin())  // stale hint of the 230 record
        assertTrue(t.view!!.stale)
        val late = t.begin(); t.apply(pickedOld, late)                              // an older record: still stale, not P-hidden
        assertTrue(t.view!!.stale); assertEquals(230L, t.view!!.orderSeq); assertTrue(a in OrderView.visible(tabs, t.view).map { it.txn })
        t.apply(OrderView.Read.Answer(OrderView.parse(snap(v2, 230, 230, Triple(a, 230, "R")), null)!!), t.begin())
        assertFalse(t.view!!.stale)                                                 // the same or newer record recovers
    }

    @Test fun twoDevicesReadTheSameRecordAndHideTheSameTxn() {
        val record = snap(v1, 222, 221, Triple(a, 222, "P")).settled(a to 222)
        val (one, _) = device { record }; val (two, callsTwo) = device { if (it.has("ifVersion")) unchanged(v1, 222, 222).settled(a to 222) else record }
        val v1one = answer(one.snapshot(null)); val v1two = answer(two.snapshot(null))
        assertEquals(OrderView.visible(tabs, v1one), OrderView.visible(tabs, v1two))
        assertTrue(OrderView.behind(v1two))
        val later = answer(two.snapshot(v1two))                                      // UNCHANGED: no picks resent
        assertEquals(v1, callsTwo.last().getString("ifVersion")); assertFalse(OrderView.behind(later))
        assertEquals(listOf(b, c), OrderView.visible(tabs, later).map { it.txn })
    }
}
