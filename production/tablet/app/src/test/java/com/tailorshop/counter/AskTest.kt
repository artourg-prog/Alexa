package com.tailorshop.counter

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

/** 137: a push whose question Android interrupted, and the one look a night. */
class AskTest {
    private val shop = ZoneId.of("America/Los_Angeles")
    private fun at(s: String) = LocalDateTime.parse(s).atZone(shop).toInstant().toEpochMilli()
    private fun clock(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(shop).toLocalDateTime().toString()

    @Test fun aPushStaysOpenUntilAnsweredAndAtMostFiveJobs() {
        val p = Ask(Ask.PUSH, 1_000); assertEquals("answered", Ask(), p.after(p, true, false)); assertEquals("the screen's own failed look costs no try", p, p.after(p, false, false))
        var a = p; repeat(4) { a = a.after(a, false, true); assertTrue(a.open) }; assertFalse("the fifth is the last", a.after(a, false, true).open)
    }
    @Test fun aPushThatCameDuringTheLookIsNotAnsweredByIt() { val old = Ask(Ask.PUSH, 1_000); val new = Ask(Ask.PUSH, 2_000); assertEquals(new, new.after(old, true, true)); assertEquals(new, new.after(Ask(), true, false)) }
    @Test fun onePushIsOneInstallTry() { assertTrue(Ask.triedSince(1_000, 1_500)); assertFalse(Ask.triedSince(2_000, 1_500)); assertFalse(Ask.triedSince(0, 1_500)) }
    @Test fun theNightLookTakesAnyNewerBuildOnceAndOpeningDoesNot() {
        assertTrue(Ask(Ask.NIGHT, 2_000).takesAny(1_500)); assertFalse("one try a night", Ask(Ask.NIGHT, 2_000).takesAny(2_500)); assertTrue(Ask(Ask.PUSH, 2_000).takesAny(0)); assertFalse("just opened", Ask().takesAny(0))
    }
    @Test fun oneLookANightAtNineAlsoWhenTheClockChanges() {
        for ((n, w) in listOf("2026-12-30T15:00" to "2026-12-30T21:00", "2026-12-30T21:00" to "2026-12-31T21:00", "2027-03-13T22:00" to "2027-03-14T21:00", "2027-11-06T22:00" to "2027-11-07T21:00"))
            assertEquals(w, clock(at(n) + Ask.nightIn(at(n))))
    }
    @Test fun aLateNightLookWaitsOutTheEvening() {
        assertEquals(0, Ask.eveningIn(at("2026-12-30T19:54:59"))); assertEquals(0, Ask.eveningIn(at("2026-12-30T20:15"))); assertEquals("2026-12-30T20:15:01", clock(at("2026-12-30T19:55") + Ask.eveningIn(at("2026-12-30T19:55"))))
    }
    /** The job is planned before anything is asked, on the push's own call; armed again after an update and a restart; no repeating job. */
    @Test fun thePushPlansItsJobFirst() {
        val d = File("src/main/java/com/tailorshop/counter"); val s = File(d, "Support.kt").readText(); val look = s.substringAfter("fun look(").substringBefore("\n    }")
        assertTrue(look.indexOf("SupportJob.schedule") in 0 until look.indexOf("lane.execute")); assertFalse(s.contains("setPeriodic"))
        assertTrue(File(d, "Updater.kt").readText().substringAfter("class Restart").contains("Support.NightJob.plan(ctx)"))
        assertTrue(File("src/main/AndroidManifest.xml").readText().contains(".Support\$NightJob"))
    }
}
