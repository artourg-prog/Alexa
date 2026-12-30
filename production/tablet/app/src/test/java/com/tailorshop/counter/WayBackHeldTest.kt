package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// 134 (Receipts Mac 8214905964): the way back keeps a finish 132 held for its past day. Made-up data: the list as Sofia 132 wrote it
// (resources/q132-held.json, from 132's own midnight test), its held finish made five days old, handed to this build.
class WayBackHeldTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun a132ListWithAFiveDayOldHeldFinishIsKeptAndShown() {
        val d = tmp.newFolder()
        File(d, "finish-config.json").writeText("{\"url\":\"https://fake.test\",\"secret\":\"x\",\"workers\":[\"Andrei\",\"Boris\"]}")
        val list = JSONArray(javaClass.classLoader!!.getResource("q132-held.json")!!.readText())
        val fiveDays = System.currentTimeMillis() - 5 * 86400_000L
        for (k in 0 until list.length()) list.getJSONObject(k).let { if (it.optString("scan") == "HELD") it.put("createdMs", fiveDays).put("sentMs", fiveDays) }
        File(d, "finish-queue.json").writeText(list.toString())
        val calls = mutableListOf<JSONObject>()
        val f = Finishes(d, poster = { _, b -> calls += b; JSONObject().put("ok", true).put("status", "ACCEPTED") })
        val held = f.all().single { it.receipt == "9999412" }
        assertEquals("HELD", held.scan); assertTrue(held.reason.startsWith("PAST_DAY"))
        // a save (another finish) runs 120's 24-hour cleanup; then a pass
        f.add("Boris", "9999420", sendSms = false); f.sync()
        val g = Finishes(d, poster = { _, b -> calls += b; JSONObject().put("ok", true).put("status", "ACCEPTED") })
        val again = g.all().singleOrNull { it.scanId == held.scanId }
        assertTrue("still there after the cleanup", again != null)
        assertEquals("HELD", again!!.scan); assertEquals("2026-12-29", again.workday); assertEquals("HELD", again.sms)
        assertEquals("on the home list's held part", listOf(held.scanId), g.pastDayHeldItems().map { it.scanId })
        assertEquals("Not in Daily Report · held for owner review", Finishes.overviewLine(again).substringBefore(" · SMS"))
        assertTrue("never sent anywhere", calls.none { it.toString().contains("9999412") })
    }
}
