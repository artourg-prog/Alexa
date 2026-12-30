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

/**
 * 120 (Receipts Mac 8210573128 on Sofia Mac's Google-off day 8210566571). Made-up data only.
 *  - Finding 4: a Picked up tap that went to Google before the final word is asked at the database after it, with its own id.
 *  - Findings 5–7: after the final word nothing asks the network on a timer.
 *  - Finding 1: after the final word Android's Google check (VALIDATED) no longer holds the work or the update look.
 * The finding-4 test and the source guards use nothing new, so they run (and fail) on 119 too.
 */
class SwitchDayTest {
    @get:Rule val tmp = TemporaryFolder()
    private val TX1 = "r-" + "c".repeat(32)
    private val TX2 = "r-" + "d".repeat(32)
    private var now = 1798574400000L
    private var final = false
    private var tapAnswer = "google decides"
    private val taps = mutableListOf<String>()      // the op ids the database was asked with
    private val google = mutableListOf<String>()
    private var down = false
    private val wire: (String, JSONObject) -> String = { fn, b ->
        if (down) throw java.io.IOException("HTTP 503")
        when (fn) {
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("as_of", now).put("snap", "s$now").put("final", final).put("paused", final)
                .put("orders", JSONArray()).toString()
            "shop_pickup_tap" -> { val op = b.getJSONObject("p_tap").getString("opId"); taps += op
                if (tapAnswer == "google decides") JSONObject().put("ok", false).put("error", "google decides").toString()
                else JSONObject().put("ok", true).put("opId", op).put("result", tapAnswer).toString() }
            else -> throw java.io.IOException("HTTP 404")
        }
    }
    private var googleAnswers = true
    private fun googlePost(url: String, b: JSONObject): JSONObject {
        google += b.getString("mode")
        if (!googleAnswers) throw java.net.SocketTimeoutException("Google blocked")
        return when (b.getString("mode")) {
            "pickupRequest" -> JSONObject().put("result", "QUEUED")
            else -> JSONObject().put("states", JSONObject())
        }
    }
    private fun dir(): File = tmp.newFolder().also {
        File(it, "pickup-config.json").writeText(JSONObject().put("url", "https://script.google.com/macros/s/made-up/exec").put("secret", "x").toString())
    }
    private fun direct(d: File) = Direct(d, wire = wire, pass = { "c".repeat(64) }, now = { now })
    private fun pickups(d: File) = Pickups(d, poster = ::googlePost, reads = direct(d), clock = { now })

    @Test fun aTapGoogleTookBeforeTheFinalWordIsAskedAtTheDatabaseOnceAfterIt() {
        val d = dir(); direct(d).orders()
        // before the final word: the database says "Google decides"; one tap reaches Google (QUEUED there), one finds Google blocked
        val p = pickups(d)
        p.addOrReuse("9999101", TX1); p.sync()
        googleAnswers = false; now += 1
        p.addOrReuse("9999102", TX2); p.sync()
        val queued = p.latest("9999101", TX1)!!; val blocked = p.latest("9999102", TX2)!!
        assertEquals("google", queued.via); assertTrue(queued.sent)
        assertEquals("google", blocked.via); assertFalse(blocked.sent)
        // the final word; Google rests from here
        final = true; tapAnswer = "PICKED_UP"; now += Direct.DOWN_MS + 1; direct(d).orders(); taps.clear(); google.clear()
        val after = pickups(d); after.sync()
        assertEquals("each asked at the database with its own id, once", listOf(queued.id, blocked.id).sorted(), taps.sorted())
        assertEquals("APPLIED", after.latest("9999101", TX1)!!.status); assertEquals("db", after.latest("9999101", TX1)!!.via)
        assertEquals("APPLIED", after.latest("9999102", TX2)!!.status); assertEquals("db", after.latest("9999102", TX2)!!.via)
        assertEquals("Google was asked after the final word: $google", emptyList<String>(), google)
        // closed: never asked again
        now += 60_000; pickups(d).sync(); pickups(d).sync()
        assertEquals(2, taps.size)
    }

    /** Blocker 1 (Receipts Cloud 8211001608): database down → tap → database back → PICKED_UP, no restart, no hand action. */
    @Test fun aTapKeptWhileTheDatabaseIsDownGoesWhenItIsBack() {
        val d = dir(); final = true; tapAnswer = "PICKED_UP"; direct(d).orders(); taps.clear(); google.clear()
        // the screen keeps it: the re-read failed only because the database was out of reach, and the database decides
        assertTrue(OrderIndex.pickupKept(OrderIndex.NOT_REFRESHED, databaseDecides = true))
        down = true
        val p = pickups(d); assertTrue(p.addOrReuse("9999104", TX1)); p.sync()
        assertFalse("not sent while the database is down", p.latest("9999104", TX1)!!.sent)
        assertTrue("kept on the phone", p.pending().isNotEmpty()); assertTrue(p.databaseDown())
        // the background job asks again only for this reason, after the final word
        assertTrue(SwitchDay.jobAgain(unfinished = true, finalWord = true, databaseUnreached = p.databaseDown()))
        down = false; now += Direct.DOWN_MS + 1
        p.sync()                                                   // the same process: the job's next run or the push's "joined"
        assertEquals("APPLIED", p.latest("9999104", TX1)!!.status); assertEquals("db", p.latest("9999104", TX1)!!.via)
        assertEquals("Google was asked: $google", emptyList<String>(), google)
        assertFalse(SwitchDay.jobAgain(unfinished = false, finalWord = true, databaseUnreached = false))
    }

    @Test fun aFailedReReadStillRefusesBeforeTheFinalWordAndAKnownPickupAlways() {
        assertFalse("Google decides: a failed re-read refuses, as before", OrderIndex.pickupKept(OrderIndex.NOT_REFRESHED, databaseDecides = false))
        assertFalse(OrderIndex.pickupKept("Picked up · 12/28/26", databaseDecides = true))
        assertFalse(OrderIndex.pickupKept("Pickup status conflicting — check the tablet", databaseDecides = true))
        assertTrue(OrderIndex.pickupKept("Not picked up", databaseDecides = false))
    }

    @Test fun beforeTheFinalWordATapGoogleTookStaysGoogles() {
        val d = dir(); direct(d).orders()
        val p = pickups(d); p.addOrReuse("9999103", TX1); p.sync(); taps.clear()
        now += Direct.DOWN_MS + 1; pickups(d).sync()
        assertEquals("not asked twice before the final word", emptyList<String>(), taps)
        assertEquals("google", pickups(d).latest("9999103", TX1)!!.via)
    }

    @Test fun afterTheFinalWordATimerAsksNothing() {
        for (r in SwitchDay.Reason.values()) assertTrue("before the final word as in 119: $r", SwitchDay.mayAsk(r, finalWord = false))
        assertFalse(SwitchDay.mayAsk(SwitchDay.Reason.TIMER, finalWord = true))
        for (r in listOf(SwitchDay.Reason.SAVE, SwitchDay.Reason.PUSH, SwitchDay.Reason.OPEN)) assertTrue(SwitchDay.mayAsk(r, finalWord = true))
        // the background job: before the final word as in 119; after it only while the database can't be reached
        assertTrue(SwitchDay.jobAgain(unfinished = true, finalWord = false, databaseUnreached = false))
        assertFalse(SwitchDay.jobAgain(unfinished = true, finalWord = true, databaseUnreached = false))
        assertTrue(SwitchDay.jobAgain(unfinished = true, finalWord = true, databaseUnreached = true))
        assertFalse(SwitchDay.jobAgain(unfinished = false, finalWord = true, databaseUnreached = true))
    }

    @Test fun afterTheFinalWordGooglesCheckDoesNotDecide() {
        assertFalse("before: validated needed, as 118", SwitchDay.online(internet = true, validated = false, finalWord = false))
        assertTrue(SwitchDay.online(internet = true, validated = true, finalWord = false))
        assertTrue("after: internet is enough", SwitchDay.online(internet = true, validated = false, finalWord = true))
        assertFalse(SwitchDay.online(internet = false, validated = false, finalWord = true))
        val d = tmp.newFolder(); assertFalse(SwitchDay.finalHeard(d))
        final = true; direct(d).orders(); assertTrue(SwitchDay.finalHeard(d))
    }

    // Source guards (no new names, so they compile on 119 and fail there): every timer path and both jobs go through the rule.
    private fun src(name: String) = File("src/main/java/com/tailorshop/counter/$name").readText()

    @Test fun everyTimerPathOnTheScreenAsksTheRule() {
        val t = src("TouchActivity.kt")
        val ticker = t.substringAfter("private val ticker").substringBefore("main.postDelayed(this, 5000)")
        assertTrue("the 5 s tick", ticker.contains("Reason.TIMER"))
        val status = t.substringAfter("\"status\" ->").substringBefore("reply(id")
        assertTrue("the screen's 2 s status question", status.contains("Reason.TIMER"))
        val overview = t.substringAfter("private fun overviewJson()").substringBefore("@Volatile private var findsReadAt")
        assertTrue("the home screen's 5 s overview", overview.contains("Reason.TIMER"))
        val finds = t.substringAfter("private fun findsInto(").substringBefore("val tablet =")
        assertTrue("the two-minute re-read of open searches", finds.contains("Reason.TIMER"))
        val keep = t.substringAfter("private fun savePickupObserved(").substringBefore("if (!pickups.addOrReuse(")
        assertTrue("a Picked up with the database out of reach is kept after the final word (blocker 1)", keep.contains("finalHeard"))
        val resume = t.substringAfter("override fun onResume()").substringBefore("override fun onNewIntent")
        assertTrue("one look on opening", resume.contains("synchronizeQueues()"))
    }

    @Test fun bothJobsTakeTheirNetworkFromTheRule() {
        val q = src("QueueJob.kt"); val u = src("Updater.kt")
        assertFalse("QueueJob: NETWORK_TYPE_ANY means validated by Google's check", q.contains("setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)"))
        assertTrue(q.contains("SwitchDay.network("))
        assertTrue("QueueJob asks again by the rule", q.contains("SwitchDay.jobAgain("))
        assertTrue("the job's own next run is never skipped as already waiting", q.contains("fromTheJob = true"))
        assertFalse("UpdateJob: the same", u.contains("setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)"))
        assertTrue(u.contains("SwitchDay.network("))
        val a = File("src/main/java/com/tailoring24/updates/UpdateAvailability.java").readText()
        assertFalse("the update look: not VALIDATED alone", a.substringAfter("static boolean online(").substringBefore("}").contains("NET_CAPABILITY_VALIDATED"))
    }
}
