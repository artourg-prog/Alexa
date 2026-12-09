package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// Rollback check (Pickups-Builder #8): the released 0.90 code (a70bf95) reading a pickup queue written by 0.93 (09c8a65), as
// after an in-place reinstall of 0.90 with app data kept. Not part of any release. Fake server, synthetic values only.
class RollbackQueueTest {
    @get:Rule val tmp = TemporaryFolder()
    private val tx = "r-" + "c".repeat(32)

    @Test fun released090ReadsA093QueueAndNeverResendsACommittedOrPendingTap() {
        val d = tmp.newFolder(); File(d, "pickup-config.json").writeText("{\"url\":\"https://fake.test\",\"secret\":\"x\"}")
        val now = System.currentTimeMillis()
        fun rec(id: String, status: String, sent: Boolean, route: String, seq: Long) = JSONObject().put("id", id).put("receipt", "26490")
            .put("at", now).put("sent", sent).put("status", status).put("resolved", false).put("sentAt", if (sent) now else 0L)
            .put("txn", tx).put("shown", "").put("route", route).put("orderSeq", seq)
        // exactly the fields 0.93's save() writes
        File(d, "pickup-queue.json").writeText(JSONArray()
            .put(rec("00000000-0000-4000-8000-000000000001", "APPLIED", true, "commit", 221))   // committed under 0.93
            .put(rec("00000000-0000-4000-8000-000000000002", "PENDING", true, "commit", 222))   // recorded, MASTER pending
            .put(rec("00000000-0000-4000-8000-000000000003", "", false, "", -1)).toString())     // saved, never sent
        val calls = mutableListOf<JSONObject>()
        val p = Pickups(d, poster = { _, b -> calls += JSONObject(b.toString()); when (b.getString("mode")) {
            "pickupStatus" -> JSONObject().put("result", "OK").put("states", JSONObject()
                .put("00000000-0000-4000-8000-000000000002", "APPLIED").put("00000000-0000-4000-8000-000000000003", "QUEUED"))
            else -> JSONObject().put("result", "QUEUED") } })
        assertEquals(null, p.warning())                                                         // the file is read, not set aside
        assertTrue(p.toCheck().isEmpty())                                                      // nothing flagged after the reinstall
        p.sync()
        val requests = calls.filter { it.getString("mode") == "pickupRequest" }.map { it.getString("requestId") }
        assertEquals(listOf("00000000-0000-4000-8000-000000000003"), requests)                  // only the never-sent tap
        val polled = calls.filter { it.getString("mode") == "pickupStatus" }.flatMap { c -> (0 until c.getJSONArray("requestIds").length()).map { c.getJSONArray("requestIds").getString(it) } }
        assertTrue("00000000-0000-4000-8000-000000000002" in polled)                            // PENDING asked by status only
        assertTrue("00000000-0000-4000-8000-000000000001" !in polled)                           // settled: left alone
        assertTrue(p.toCheck().isEmpty())
    }
}
