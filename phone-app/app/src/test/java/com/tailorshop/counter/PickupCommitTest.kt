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

// Direct MASTER write (Pickups-Builder #8, server contract of Pickups-Builder PR #9): a tap with a Txn goes as pickupCommit with
// its own id as opId; only COMMITTED / ALREADY settle it; PENDING stays on screen and is asked again with the same opId; an older
// server (DENIED to pickupCommit) gets the old pickupRequest. Fake server only: nothing here reaches a real service.
class PickupCommitTest {
    @get:Rule val tmp = TemporaryFolder()
    private val tx = "r-" + "c".repeat(32)

    private class FakeServer {
        val calls = mutableListOf<JSONObject>()
        val commitAnswers = ArrayDeque<String>()   // next pickupCommit results; "THROW" = a lost reply
        var commitDefault = "COMMITTED"
        var requestResult = "QUEUED"; val states = JSONObject()
        fun post(url: String, b: JSONObject): JSONObject { calls += JSONObject(b.toString()); return when (b.getString("mode")) {
            "pickupCommit" -> { val r = commitAnswers.removeFirstOrNull() ?: commitDefault
                if (r == "THROW") throw java.io.IOException("lost reply")
                JSONObject().put("result", r).put("opId", b.getString("opId")).put("orderSeq", 221) }
            "pickupRequest" -> JSONObject().put("result", requestResult)
            else -> JSONObject().put("result", "OK").put("states", states)
        } }
        fun mode(m: String) = calls.filter { it.getString("mode") == m }
    }

    private fun setup(): File = tmp.newFolder().also { File(it, "pickup-config.json").writeText("{\"url\":\"https://fake.test\",\"secret\":\"x\"}") }
    private fun tap(p: Pickups): Pickups.Req { assertTrue(p.addOrReuse("26490", tx)); return p.latest("26490", tx)!! }

    @Test fun aTapIsCommittedAtOnceWithOnlyTheSmallFields() {
        val d = setup(); val s = FakeServer(); val p = Pickups(d, poster = s::post)
        val r = p.commitNow(tap(p).id)!!
        assertEquals("APPLIED", r.status); assertTrue(r.status in Pickups.DONE)
        val call = s.mode("pickupCommit").single()
        assertEquals(setOf("secret", "mode", "opId", "txn", "action"), call.keys().asSequence().toSet())
        assertEquals(r.id, call.getString("opId")); assertEquals(tx, call.getString("txn")); assertEquals("pickup", call.getString("action"))
        assertTrue(s.mode("pickupRequest").isEmpty())
        call.remove("secret"); assertTrue("payload without the key: ${call.toString().length} B", call.toString().length < 150)
        assertFalse(p.pendingFor("26490", tx) && p.latest("26490", tx)!!.status !in Pickups.DONE)
    }

    @Test fun aLostReplyIsResentWithTheSameOpIdAndNeverAsANewTap() {
        val d = setup(); val s = FakeServer().apply { commitAnswers += "THROW"; commitAnswers += "THROW" }; val p = Pickups(d, poster = s::post)
        val id = tap(p).id
        assertEquals("", p.commitNow(id)!!.status)                         // network failure: nothing settled, still on the phone
        runCatching { p.sync() }                                            // fails again
        assertTrue(p.addOrReuse("26490", tx))                               // a second tap reuses the same request
        p.sync()
        assertEquals("APPLIED", p.latest("26490", tx)!!.status)
        assertEquals(3, s.mode("pickupCommit").size)
        assertEquals(setOf(id), s.mode("pickupCommit").map { it.getString("opId") }.toSet())
    }

    @Test fun pendingStaysOnScreenAndIsAskedAgainBySameOpIdUntilMasterReadsBack() {
        val d = setup(); val s = FakeServer().apply { commitAnswers += "PENDING"; commitAnswers += "PENDING" }; val p = Pickups(d, poster = s::post)
        val id = tap(p).id
        val r = p.commitNow(id)!!
        assertEquals(Pickups.PENDING, r.status); assertFalse(r.status in Pickups.DONE)
        assertTrue(p.pendingFor("26490", tx))                               // no second button, not a pickup either
        assertEquals("Picked up — recorded, saving to MASTER", Pickups.stateText(r))
        assertTrue(p.sync().confirmed.isEmpty())                            // still PENDING
        val out = p.sync()                                                  // the server's retry has written MASTER
        assertEquals("APPLIED", p.latest("26490", tx)!!.status); assertEquals(listOf(id), out.confirmed.map { it.id })
        assertTrue(s.mode("pickupStatus").isEmpty()); assertTrue(s.mode("pickupRequest").isEmpty())
        assertEquals(setOf(id), s.mode("pickupCommit").map { it.getString("opId") }.toSet())
    }

    @Test fun pendingSurvivesARestartAndKeepsItsOpId() {
        val d = setup(); val s = FakeServer().apply { commitAnswers += "PENDING" }
        val id = Pickups(d, poster = s::post).let { p -> val i = tap(p).id; p.commitNow(i); i }
        val again = Pickups(d, poster = s::post)                            // the app restarted
        assertEquals(Pickups.PENDING, again.latest("26490", tx)!!.status)
        again.sync()
        assertEquals("APPLIED", again.latest("26490", tx)!!.status)
        assertEquals(listOf(id, id), s.mode("pickupCommit").map { it.getString("opId") })
        assertEquals("commit", JSONArray(File(d, "pickup-queue.json").readText()).getJSONObject(0).getString("route"))
    }

    @Test fun busyRecordsNothingAndTheSameOpIdIsSentAgain() {
        val d = setup(); val s = FakeServer().apply { commitAnswers += "BUSY"; commitAnswers += "FULL" }; val p = Pickups(d, poster = s::post)
        val id = tap(p).id
        assertEquals("", p.commitNow(id)!!.status); p.sync(); p.sync()
        assertEquals("APPLIED", p.latest("26490", tx)!!.status)
        assertEquals(listOf(id, id, id), s.mode("pickupCommit").map { it.getString("opId") })
    }

    @Test fun alreadyPickedUpInMasterSettlesTheTap() {
        val d = setup(); val s = FakeServer().apply { commitDefault = "ALREADY" }; val p = Pickups(d, poster = s::post)
        assertEquals("ALREADY_PICKED_UP", p.commitNow(tap(p).id)!!.status)
        assertTrue(p.toCheck().isEmpty())
    }

    @Test fun notReadyAndNotInMasterAreActionableAndNeverPickups() {
        for (answer in listOf("NOT_READY", "NOT_IN_MASTER", "EXPIRED")) {
            val d = setup(); val s = FakeServer().apply { commitDefault = answer }; val p = Pickups(d, poster = s::post)
            val r = p.commitNow(tap(p).id)!!
            assertEquals(answer, r.status); assertTrue(r.status in Pickups.UNRESOLVED)
            assertEquals(listOf(r.id), p.toCheck().map { it.id })
            assertFalse(p.pendingFor("26490", tx))                          // the row may be looked up and tapped again
            assertTrue(Pickups.problemText(r.number(), r.status).startsWith("#26490: "))
            p.sync(); assertEquals(1, s.mode("pickupCommit").size)          // a final answer is never resent
        }
    }

    @Test fun anOlderServerGetsTheOldRequestUnderTheSameId() {
        val d = setup(); val s = FakeServer().apply { commitDefault = "DENIED" }; val p = Pickups(d, poster = s::post)
        val id = tap(p).id
        assertEquals("", p.commitNow(id)!!.status)                          // DENIED to pickupCommit: left for the queue
        val out = p.sync()
        assertFalse(out.denied)
        assertEquals(id, s.mode("pickupRequest").single().getString("requestId"))
        assertEquals("Picked up — sent, waiting for the tablet", Pickups.stateText(p.latest("26490", tx)!!))
        s.calls.clear(); s.commitDefault = "COMMITTED"; s.states.put(id, "APPLIED"); p.sync()
        assertTrue(s.mode("pickupCommit").isEmpty())                        // a tablet request stays one: asked by pickupStatus
        assertEquals("APPLIED", p.latest("26490", tx)!!.status)
    }

    @Test fun aRefusedKeyAfterPendingIsReportedAsRefused() {
        val d = setup(); val s = FakeServer().apply { commitAnswers += "PENDING"; commitDefault = "DENIED" }; val p = Pickups(d, poster = s::post)
        p.commitNow(tap(p).id)
        assertTrue(p.sync().denied)
        assertTrue(s.mode("pickupRequest").isEmpty())
        assertEquals(Pickups.PENDING, p.latest("26490", tx)!!.status)
    }

    @Test fun aTapWithoutTxnNeverUsesPickupCommit() {
        val d = setup(); val s = FakeServer(); val p = Pickups(d, poster = s::post)
        assertTrue(p.addOrReuse("26490", "")); val id = p.latest("26490")!!.id
        p.commitNow(id); p.sync()
        assertTrue(s.mode("pickupCommit").isEmpty())
        assertEquals(id, s.mode("pickupRequest").single().getString("requestId"))
    }

    @Test fun aTapSentTheOldWayBeforeTheUpdateIsStillAskedTheOldWay() {
        val d = setup()
        File(d, "pickup-queue.json").writeText(JSONArray().put(JSONObject().put("id", "0a0b0c0d-0000-4000-8000-000000000001")
            .put("receipt", "26490").put("at", System.currentTimeMillis()).put("sent", true).put("status", "QUEUED")
            .put("sentAt", System.currentTimeMillis()).put("txn", tx)).toString())
        val s = FakeServer(); val p = Pickups(d, poster = s::post)
        p.sync()
        assertTrue(s.mode("pickupCommit").isEmpty())
        assertEquals(1, s.mode("pickupStatus").size)
    }

    @Test fun aLateAnswerNeverUndoesASettledTap() {
        val d = setup(); val s = FakeServer(); val p = Pickups(d, poster = s::post)
        val id = tap(p).id
        p.sync()                                                            // COMMITTED by the queue first
        s.commitDefault = "PENDING"
        assertEquals("APPLIED", p.commitNow(id)!!.status)                   // a settled tap is not sent again
        assertEquals(1, s.mode("pickupCommit").size)
    }
}
