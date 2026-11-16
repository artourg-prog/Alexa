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

// Direct MASTER write (Pickups-Builder #8; server contract of Pickups-Builder PR #9 @ 07f8f6c). A tap with a Txn goes as
// pickupCommit with its own id as opId. Only COMMITTED / ALREADY (MASTER read back) settle it. After PENDING the server owns
// the write and the phone only reads pickupStatus. One route per tap: DENIED never sends it as pickupRequest.
// The fake below models the server's rules (opId repeat, one MASTER write per order, readback); nothing here reaches a real
// service, and every value is synthetic.
class PickupCommitTest {
    @get:Rule val tmp = TemporaryFolder()
    private val tx = "r-" + "c".repeat(32)
    private val tx2 = "r-" + "d".repeat(32)

    /** One server shared by every device in a test. */
    private class Server {
        val calls = mutableListOf<JSONObject>()
        val ready = mutableSetOf<String>()               // txns on the ready list
        val picked = mutableSetOf<String>()              // txns recorded as picked up (the order record)
        val inMaster = mutableSetOf<String>()            // txns MASTER's own row reads back as picked up
        val ops = mutableMapOf<String, Pair<String, String>>() // opId -> (txn, result)
        val legacy = mutableListOf<String>()             // ids sent as pickupRequest
        var masterWrites = 0
        var masterOk = true                              // false: MASTER write fails, the server retries it later
        var dropBefore = 0                               // requests lost before the server sees them
        var dropAfter = 0                                // replies lost after the server did the work (lost ACK)
        var busy = 0; var denied = false; var forced: String? = null

        fun post(url: String, b: JSONObject): JSONObject {
            calls += JSONObject(b.toString())
            if (dropBefore > 0) { dropBefore--; throw java.io.IOException("no network") }
            val reply = handle(b)
            if (dropAfter > 0) { dropAfter--; throw java.io.IOException("reply lost") }
            return reply
        }

        private fun writeMaster(t: String): Boolean { if (!masterOk) return false; if (inMaster.add(t)) masterWrites++; return true }

        private fun handle(b: JSONObject): JSONObject = when (b.getString("mode")) {
            "pickupCommit" -> {
                val id = b.getString("opId"); val t = b.getString("txn")
                val r = when {
                    denied -> "DENIED"
                    busy > 0 -> { busy--; "BUSY" }
                    forced != null -> forced!!
                    id in legacy -> "BAD_REQUEST"
                    ops[id] != null && ops.getValue(id).first != t -> "BAD_REQUEST"
                    ops[id] != null -> ops.getValue(id).second.let { if (it == "PENDING" && writeMaster(t)) "COMMITTED" else it }
                    t in picked -> if (t in inMaster) "ALREADY" else "PENDING"
                    t !in ready -> "NOT_READY"
                    else -> { picked += t; ready -= t; if (writeMaster(t)) "COMMITTED" else "PENDING" }
                }
                if (r !in setOf("DENIED", "BUSY", "BAD_REQUEST") && forced == null) ops[id] = t to r
                JSONObject().put("result", r).put("opId", id).put("orderSeq", 221)
            }
            "pickupStatus" -> {
                val states = JSONObject(); val ids = b.getJSONArray("requestIds")
                for (i in 0 until ids.length()) { val id = ids.getString(i); val op = ops[id]
                    states.put(id, when {
                        op == null -> if (id in legacy) "QUEUED" else "UNKNOWN"
                        op.second == "PENDING" && writeMaster(op.first) -> { ops[id] = op.first to "COMMITTED"; "APPLIED" } // server retry
                        op.second == "PENDING" -> "QUEUED"
                        op.second == "COMMITTED" -> "APPLIED"
                        op.second == "ALREADY" -> "ALREADY_PICKED_UP"
                        op.second == "EXPIRED" -> "EXPIRED"                  // 9a1b3ae: the drain's bounded end
                        else -> "NOT_FOUND"
                    }) }
                JSONObject().put("result", if (denied) "DENIED" else "OK").put("states", states)
            }
            "pickupRequest" -> { legacy += b.getString("requestId"); JSONObject().put("result", if (denied) "DENIED" else "QUEUED") }
            else -> JSONObject().put("result", "DENIED")
        }

        fun mode(m: String) = calls.filter { it.getString("mode") == m }
    }

    private fun device(): File = tmp.newFolder().also { File(it, "pickup-config.json").writeText("{\"url\":\"https://fake.test\",\"secret\":\"x\"}") }
    private fun tap(p: Pickups, t: String = tx, number: String = "26490"): String { assertTrue(p.addOrReuse(number, t)); return p.latest(number, t)!!.id }
    private fun status(p: Pickups, t: String = tx) = p.latest("26490", t)!!.status

    @Test fun aTapIsCommittedAtOnceWithOnlyTheSmallFields() {
        val s = Server().apply { ready += tx }; val p = Pickups(device(), poster = s::post)
        val r = p.commitNow(tap(p))!!
        assertEquals("APPLIED", r.status); assertEquals(1, s.masterWrites)
        val call = s.mode("pickupCommit").single()
        assertEquals(setOf("secret", "mode", "opId", "txn", "action"), call.keys().asSequence().toSet())
        assertEquals(r.id, call.getString("opId")); assertEquals(tx, call.getString("txn")); assertEquals("pickup", call.getString("action"))
        call.remove("secret"); assertTrue("payload without the key: ${call.toString().length} B", call.toString().length <= 130)
        assertTrue(s.mode("pickupRequest").isEmpty())
        p.sync(); assertEquals(1, s.calls.size)                              // settled: nothing more is sent
    }

    @Test fun aLostAckAfterTheCommitIsResentWithTheSameOpIdAndNeverWritesTwice() {
        val s = Server().apply { ready += tx; dropAfter = 2 }; val p = Pickups(device(), poster = s::post)
        val id = tap(p)
        assertEquals("", p.commitNow(id)!!.status)                          // done on the server, the reply was lost
        assertTrue(p.pendingFor("26490", tx))                                // still on the phone, no second button
        runCatching { p.sync() }                                             // lost again
        p.sync()
        assertEquals("APPLIED", status(p)); assertEquals(1, s.masterWrites)
        assertEquals(listOf(id, id, id), s.mode("pickupCommit").map { it.getString("opId") })
    }

    @Test fun aRequestLostBeforeTheServerIsSentAgainUnderTheSameOpId() {
        val s = Server().apply { ready += tx; dropBefore = 1 }; val p = Pickups(device(), poster = s::post)
        val id = tap(p)
        assertEquals("", p.commitNow(id)!!.status); assertEquals(0, s.masterWrites)
        p.sync()
        assertEquals("APPLIED", status(p)); assertEquals(1, s.masterWrites)
        assertEquals(setOf(id), s.mode("pickupCommit").map { it.getString("opId") }.toSet())
    }

    @Test fun aRepeatTapIsTheSameOperation() {
        val s = Server().apply { ready += tx; dropBefore = 1 }; val p = Pickups(device(), poster = s::post)
        val id = tap(p); p.commitNow(id)
        assertEquals(id, tap(p))                                             // the second tap reuses the saved request
        p.commitNow(id)
        assertEquals("APPLIED", status(p)); assertEquals(1, s.masterWrites)
        assertEquals(setOf(id), s.mode("pickupCommit").map { it.getString("opId") }.toSet())
    }

    @Test fun afterPendingThePhoneOnlyReadsTheStatusAndTheServerFinishes() {
        val s = Server().apply { ready += tx; masterOk = false }; val p = Pickups(device(), poster = s::post)
        val id = tap(p)
        val r = p.commitNow(id)!!
        assertEquals(Pickups.PENDING, r.status); assertFalse(r.status in Pickups.DONE)
        assertTrue(p.pendingFor("26490", tx))                                // the row stays, no second button
        assertEquals("Picked up — recorded, saving to MASTER", Pickups.stateText(r))
        assertTrue(p.sync().confirmed.isEmpty()); assertEquals(Pickups.PENDING, status(p)) // QUEUED: still PENDING
        s.masterOk = true
        val out = p.sync()
        assertEquals("APPLIED", status(p)); assertEquals(listOf(id), out.confirmed.map { it.id }); assertEquals(1, s.masterWrites)
        assertEquals(1, s.mode("pickupCommit").size)                         // never resubmitted after acceptance
        assertEquals(2, s.mode("pickupStatus").size); assertTrue(s.mode("pickupRequest").isEmpty())
    }

    @Test fun pendingSurvivesARestartAndIsStillAskedByItsId() {
        val d = device(); val s = Server().apply { ready += tx; masterOk = false }
        val id = Pickups(d, poster = s::post).let { p -> val i = tap(p); p.commitNow(i); i }
        val again = Pickups(d, poster = s::post)                             // the app restarted
        assertEquals(Pickups.PENDING, status(again))
        assertEquals("commit", JSONArray(File(d, "pickup-queue.json").readText()).getJSONObject(0).getString("route"))
        s.masterOk = true; again.sync()
        assertEquals("APPLIED", status(again)); assertEquals(1, s.masterWrites)
        assertEquals(id, s.mode("pickupStatus").single().getJSONArray("requestIds").getString(0))
    }

    @Test fun busyRecordsNothingAndTheSameOpIdIsSentAgain() {
        val s = Server().apply { ready += tx; busy = 2 }; val p = Pickups(device(), poster = s::post)
        val id = tap(p)
        assertEquals("", p.commitNow(id)!!.status); p.sync(); p.sync()
        assertEquals("APPLIED", status(p)); assertEquals(1, s.masterWrites)
        assertEquals(listOf(id, id, id), s.mode("pickupCommit").map { it.getString("opId") })
    }

    @Test fun twoDevicesTappingTheSameOrderWriteMasterOnce() {
        val s = Server().apply { ready += tx }
        val a = Pickups(device(), poster = s::post); val b = Pickups(device(), poster = s::post)
        val ia = tap(a); val ib = tap(b)                                     // both showed it Ready
        assertEquals("APPLIED", a.commitNow(ia)!!.status)
        assertEquals("ALREADY_PICKED_UP", b.commitNow(ib)!!.status)          // the other device's pickup, read back in MASTER
        assertEquals(1, s.masterWrites)
        assertTrue(a.toCheck().isEmpty()); assertTrue(b.toCheck().isEmpty())
    }

    @Test fun theSecondDeviceWaitsWhileTheFirstDevicesMasterWriteIsPending() {
        val s = Server().apply { ready += tx; masterOk = false }
        val a = Pickups(device(), poster = s::post); val b = Pickups(device(), poster = s::post)
        val ia = tap(a); val ib = tap(b)
        assertEquals(Pickups.PENDING, a.commitNow(ia)!!.status)
        assertEquals(Pickups.PENDING, b.commitNow(ib)!!.status)              // ALREADY only once MASTER shows it
        s.masterOk = true; a.sync(); b.sync()
        assertEquals("APPLIED", status(a)); assertEquals("APPLIED", status(b)); assertEquals(1, s.masterWrites)
    }

    @Test fun twoDifferentOrdersWithTheSameNumberStayApart() {
        val s = Server().apply { ready += tx; ready += tx2 }; val p = Pickups(device(), poster = s::post)
        p.commitNow(tap(p, tx))
        assertEquals("APPLIED", status(p, tx)); assertFalse(p.pendingFor("26490", tx2))
        assertTrue(tx2 in s.ready)                                           // the other order is untouched
    }

    @Test fun finalServerResultsAreActionableAndNeverResent() {
        for (answer in listOf("NOT_READY", "NOT_IN_MASTER", "EXPIRED", "BAD_REQUEST")) {
            val s = Server().apply { ready += tx; forced = answer }; val p = Pickups(device(), poster = s::post)
            val r = p.commitNow(tap(p))!!
            assertEquals(answer, r.status); assertTrue(r.status in Pickups.UNRESOLVED)
            assertEquals(listOf(r.id), p.toCheck().map { it.id })
            assertFalse(p.pendingFor("26490", tx))                           // may be looked up and tapped again
            assertTrue(Pickups.problemText(r.number(), r.status).startsWith("#26490: "))
            p.sync(); assertEquals(1, s.calls.size)
        }
    }

    @Test fun needsReviewAndAFullRecordAreFinalButAFullWaitingListIsRetried() {
        for (answer in listOf("NEEDS_REVIEW", "FULL")) {
            val s = Server().apply { ready += tx; forced = answer }; val p = Pickups(device(), poster = s::post)
            val r = p.commitNow(tap(p))!!
            assertEquals(answer, r.status); assertTrue(r.status in Pickups.UNRESOLVED); p.sync(); assertEquals(1, s.calls.size)
        }
        // FULL with retry: true = nothing was saved; the same opId goes again later.
        var first = true
        val d = device(); val ids = mutableListOf<String>()
        val p = Pickups(d, poster = { _, body -> ids += body.optString("opId", body.getString("mode"))
            if (first) { first = false; JSONObject().put("result", "FULL").put("retry", true) } else JSONObject().put("result", "COMMITTED") })
        val id = tap(p)
        assertEquals("", p.commitNow(id)!!.status); p.sync()
        assertEquals("APPLIED", status(p)); assertEquals(listOf(id, id), ids)
    }

    @Test fun anOrderNoLongerReadyIsNotRecorded() {
        val s = Server(); val p = Pickups(device(), poster = s::post)        // not on the server's ready list
        assertEquals("NOT_READY", p.commitNow(tap(p))!!.status); assertEquals(0, s.masterWrites); assertTrue(s.picked.isEmpty())
    }

    @Test fun deniedNeverMovesATapToTheTabletRoute() {
        val s = Server().apply { ready += tx; denied = true }; val p = Pickups(device(), poster = s::post)
        val id = tap(p)
        assertEquals("", p.commitNow(id)!!.status)
        assertTrue(p.sync().denied)
        assertTrue(s.mode("pickupRequest").isEmpty())                        // no second route, ever
        s.denied = false; p.sync()                                           // key restored / server updated
        assertEquals("APPLIED", status(p)); assertEquals(setOf(id), s.mode("pickupCommit").map { it.getString("opId") }.toSet())
    }

    @Test fun aRefusedKeyAfterPendingIsReportedAndTheTapKept() {
        val s = Server().apply { ready += tx; masterOk = false }; val p = Pickups(device(), poster = s::post)
        p.commitNow(tap(p)); s.denied = true
        assertTrue(p.sync().denied)
        assertEquals(Pickups.PENDING, status(p)); assertTrue(s.mode("pickupRequest").isEmpty())
    }

    @Test fun aTapWithoutTxnNeverUsesPickupCommit() {
        val s = Server(); val p = Pickups(device(), poster = s::post)
        assertTrue(p.addOrReuse("26490", "")); val id = p.latest("26490")!!.id
        p.commitNow(id); p.sync()
        assertTrue(s.mode("pickupCommit").isEmpty()); assertEquals(listOf(id), s.legacy)
    }

    @Test fun aTapSentTheOldWayBeforeTheUpdateIsStillAskedTheOldWay() {
        val d = device()
        File(d, "pickup-queue.json").writeText(JSONArray().put(JSONObject().put("id", "0a0b0c0d-0000-4000-8000-000000000001")
            .put("receipt", "26490").put("at", System.currentTimeMillis()).put("sent", true).put("status", "QUEUED")
            .put("sentAt", System.currentTimeMillis()).put("txn", tx)).toString())
        val s = Server().apply { ready += tx }; val p = Pickups(d, poster = s::post)
        p.sync(); p.commitNow("0a0b0c0d-0000-4000-8000-000000000001")
        assertTrue(s.mode("pickupCommit").isEmpty()); assertEquals(1, s.mode("pickupStatus").size)
    }

    // Stale READY after COMMITTED (Codex 6911309720): the published list can still show the order Ready until it is republished.
    // On the device that committed it, the exact Txn covers that stale row; a receipt number alone never does.
    @Test fun aStaleReadyRowOfTheCommittedTxnIsCoveredUntilTheListCatchesUp() {
        val s = Server().apply { ready += tx }; val p = Pickups(device(), poster = s::post)
        val id = tap(p); p.commitNow(id)
        // The re-read list still has 26490 / tx Ready: the row reads as picked up and offers no second button.
        assertTrue(p.pendingFor("26490", tx))
        val r = p.latest("26490", tx)!!
        assertEquals(id, r.id); assertEquals("Picked up — saved in MASTER", Pickups.stateText(r)); assertEquals(221L, r.orderSeq)
        // A Find row for the same order shows the same; it is not a new pickup request.
        val e = FindLog.Entry("e1", 0, 0, "0000", "26490", tx, "READY", "CURRENT", "", false, 0)
        assertEquals("Picked up — saved in MASTER", FindLog.line(e, r))
        p.sync(); assertEquals(1, s.mode("pickupCommit").size)              // nothing more is sent for it
    }

    @Test fun theSameNumberWithAnotherOrNoTxnIsNeverCoveredByACommittedTap() {
        val s = Server().apply { ready += tx; ready += tx2 }; val p = Pickups(device(), poster = s::post)
        p.commitNow(tap(p))
        assertFalse(p.pendingFor("26490", tx2)); assertEquals(null, p.latest("26490", tx2)) // a reused number: its own button
        assertFalse(p.pendingFor("26490", "")); assertEquals(null, p.latest("26490", ""))   // a row without a Txn: not by number
        val other = FindLog.Entry("e2", 0, 0, "0000", "26490", tx2, "READY", "CURRENT", "", false, 0)
        assertFalse(FindLog.line(other, p.latest("26490", tx)).startsWith("Picked up"))
        assertEquals("APPLIED", p.newest("26490")!!.status)                 // counts still see the tap by number
        val id2 = tap(p, tx2); assertEquals("APPLIED", p.commitNow(id2)!!.status); assertEquals(2, s.masterWrites)
    }

    @Test fun theSavedOrderSeqSurvivesARestart() {
        val d = device(); val s = Server().apply { ready += tx }
        Pickups(d, poster = s::post).let { it.commitNow(tap(it)) }
        assertEquals(221L, Pickups(d, poster = s::post).latest("26490", tx)!!.orderSeq)
    }

    // EXPIRED compatibility (Codex 6912178050, server 9a1b3ae): the server's bounded drain can end an accepted request as
    // EXPIRED, by pickupCommit's answer or, after PENDING, by pickupStatus. Either way final, actionable, never resent.
    @Test fun expiredFromTheDrainIsFinalOnEitherRoute() {
        // After PENDING: the drain ends it as EXPIRED and pickupStatus says so.
        val s = Server().apply { ready += tx; masterOk = false }; val p = Pickups(device(), poster = s::post)
        val id = tap(p); assertEquals(Pickups.PENDING, p.commitNow(id)!!.status)
        s.ops[id] = tx to "EXPIRED"
        val out = p.sync()
        assertEquals("EXPIRED", status(p)); assertEquals(listOf(id), out.problems.map { it.id })
        assertEquals(listOf(id), p.toCheck().map { it.id }); assertFalse(p.pendingFor("26490", tx)) // may be tapped again
        assertEquals("#26490: too old — mark it on the tablet", Pickups.problemText("26490", "EXPIRED"))
        val before = s.calls.size; p.sync(); assertEquals(before, s.calls.size)  // never asked or sent again
        assertTrue(s.mode("pickupRequest").isEmpty()); assertEquals(1, s.mode("pickupCommit").size); assertEquals(0, s.masterWrites)
        // As pickupCommit's own answer (a resend after the drain expired it): the same.
        val s2 = Server().apply { ready += tx; forced = "EXPIRED" }; val p2 = Pickups(device(), poster = s2::post)
        assertEquals("EXPIRED", p2.commitNow(tap(p2))!!.status); p2.sync(); assertEquals(1, s2.calls.size)
    }

    @Test fun alreadyFromTheStatusReadAfterPendingIsASettledPickupNotAProblem() {
        val s = Server().apply { ready += tx; masterOk = false }; val p = Pickups(device(), poster = s::post)
        val id = tap(p); p.commitNow(id); s.ops[id] = tx to "ALREADY"
        val out = p.sync()
        assertEquals("ALREADY_PICKED_UP", status(p)); assertEquals(listOf(id), out.confirmed.map { it.id }); assertTrue(out.problems.isEmpty())
    }

    @Test fun aLateAnswerNeverUndoesASettledTap() {
        val s = Server().apply { ready += tx }; val p = Pickups(device(), poster = s::post)
        val id = tap(p); p.sync()
        s.forced = "PENDING"
        assertEquals("APPLIED", p.commitNow(id)!!.status); assertEquals(1, s.mode("pickupCommit").size)
    }
}
