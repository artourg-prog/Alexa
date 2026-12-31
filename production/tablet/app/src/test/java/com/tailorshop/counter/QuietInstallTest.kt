package com.tailorshop.counter

import com.tailorshop.counter.QuietInstall.Wait
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

/** 137: "install now" and every pushed update wait for a quiet moment. */
class QuietInstallTest {
    private fun at(s: String) = LocalDateTime.parse("2026-12-30T$s").atZone(ZoneId.of("America/Los_Angeles")).toInstant().toEpochMilli()
    private fun w(on: Boolean = true, idle: Long = 120_000, unsaved: Boolean = false, sending: Boolean = false, voice: Boolean = false, t: String = "15:00") = QuietInstall.wait(on, idle, unsaved, sending, voice, at(t))

    @Test fun onlyAfterTwoQuietMinutes() { assertEquals(Wait.TOUCH, w(idle = 119_999)); assertNull(w()) }
    @Test fun neverWithSomethingUnsavedOrBeingSent() { assertEquals(Wait.UNSAVED, w(unsaved = true)); assertEquals(Wait.SENDING, w(sending = true)); assertEquals(Wait.VOICE, w(voice = true)); assertEquals(Wait.SENDING, w(on = false, sending = true)) }
    @Test fun offTheScreenItGoes() { assertNull(w(on = false, idle = 0)) }
    @Test fun neverInTheEveningWindowAlsoOffTheScreen() {
        assertNull(w(t = "19:57:59")); for (t in listOf("19:58", "20:00", "20:14:59")) { assertEquals(Wait.EVENING, w(t = t)); assertEquals(Wait.EVENING, w(on = false, t = t)) }; assertNull(w(t = "20:15"))
        val n = at("20:03"); assertNull(QuietInstall.wait(false, 0, false, false, false, n + QuietInstall.againIn(Wait.EVENING, 0, n)))
    }
    @Test fun theNextLookComesWhenItCanHaveChanged() { assertEquals(20_500, QuietInstall.againIn(Wait.TOUCH, 100_000, at("15:00"))); assertTrue(QuietInstall.againIn(Wait.TOUCH, 500_000, at("15:00")) >= 1_000) }
    @Test fun aFailedTryIsNotRepeatedWithinTheHour() { assertFalse(QuietInstall.mayTry(138, 138, 1_000, 60_000)); assertTrue(QuietInstall.mayTry(139, 138, 1_000, 60_000)); assertTrue(QuietInstall.mayTry(138, 138, 0, 3600_000)); assertTrue("clock moved back", QuietInstall.mayTry(138, 138, 9_000, 1_000)) }
    @Test fun aDownloadCutOffIsTriedAgainAFewTimes() {
        assertTrue(QuietInstall.cutOff(false, true, true, 1)); assertTrue("shop not reached", QuietInstall.cutOff(false, false, false, 4)); assertFalse("the last", QuietInstall.cutOff(false, true, true, 5))
        assertFalse("the install began", QuietInstall.cutOff(true, true, true, 1)); assertFalse("no newer build", QuietInstall.cutOff(false, true, false, 1))
    }
    @Test fun aRunningJobIsNeverPlannedOver() {   // seen on the emulator: planned again, Android stopped it in the middle of the download
        val s = File("src/main/java/com/tailorshop/counter/Support.kt").readText().substringAfter("class SupportJob").substringBefore("class NightJob")
        assertTrue(s.indexOf("if (running != null)") in 0 until s.indexOf("js.schedule(")); assertTrue(s.contains("if (running == null) ctx"))
    }
    @Test fun aPushedUpdateHasNoOtherWayIn() {
        val d = File("src/main/java/com/tailorshop/counter"); assertTrue(File(d, "UpdateAvailabilityProbe.java").readText().contains("Support.want(c)"))
        val u = File(d, "Updater.kt").readText(); assertTrue("asked right before the install", u.indexOf("if (!may())") in u.indexOf("different signature\")")..u.indexOf("step(\"installing\")"))
        assertTrue(File("src/main/AndroidManifest.xml").readText().contains(".Support\$SupportJob"))
    }
}
