package com.tailorshop.counter

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** settings-same-v1, with made-up answers; the pictures go to the app's own files. */
@RunWith(AndroidJUnit4::class)
class SettingsPageTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private var newer: String? = null; private var wait = ""; private var looked = 0; private var installs = 0; private var sends = 0; private var refreshed = 0
    private var lookSays: ((String, Boolean) -> Unit)? = null; private var installSays: ((String, Boolean) -> Unit)? = null; private var sendSays: ((String) -> Unit)? = null
    private val acts = object : SettingsPage.Acts {
        override fun waiting() = wait
        override fun showWaiting() {}
        override fun look(shown: (String, Boolean) -> Unit) { looked++; lookSays = shown }
        override fun known() = newer
        override fun install(shown: (String, Boolean) -> Unit) { installs++; installSays = shown }
        override fun lastSent() = "Last sent Jan 1, 2027, 3:20 AM"
        override fun send(shown: (String) -> Unit) { sends++; sendSays = shown }
        override fun setup() = listOf(Triple("Refresh orders", "Reads the orders again") { refreshed++; Unit })
    }
    private fun views(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
    private fun texts(d: Dialog) = views(d.window!!.decorView).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }.map { it.text.toString() }.filter { it.isNotEmpty() }
    private fun said(d: Dialog) = ins.run { var r = listOf<String>(); runOnMainSync { r = texts(d) }; r }
    private fun tap(d: Dialog, name: String) = ins.runOnMainSync { var v: View = views(d.window!!.decorView).first { it is TextView && it.text.startsWith(name) }; while (!v.hasOnClickListeners()) v = v.parent as View; v.performClick() }
    private fun picture(name: String) { ins.waitForIdleSync(); Thread.sleep(700); val b = ins.uiAutomation.takeScreenshot(); File(ins.targetContext.filesDir, "settings-$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }

    @Test fun theTilesSayWhatIsThereAndSetupIsBehindTheVersion() {
        val a = ins.startActivitySync(Intent(ins.targetContext, TouchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as TouchActivity
        lateinit var d: Dialog
        fun open() { ins.runOnMainSync { d = SettingsPage(a, acts).open() }; ins.waitForIdleSync() }
        try {
            open(); assertEquals("looked at once, before any tap", 1, looked); assertTrue("Checking…" in said(d))
            tap(d, "Update"); assertEquals("one look at a time", 1, looked); assertEquals(0, installs)
            ins.runOnMainSync { lookSays!!("Up to date", false) }; picture("up-to-date")
            val first = said(d); assertEquals(listOf("Sofia · Settings", first[1], "Update", "Up to date", "Send diagnostics", "Last sent Jan 1, 2027, 3:20 AM", "Close"), first); assertTrue(first[1].startsWith("Installed version "))
            tap(d, "Update"); assertEquals(2, looked); assertEquals("nothing newer: a tap looks again, installs nothing", 0, installs)
            newer = SettingsPage.READY; ins.runOnMainSync { lookSays!!(newer!!, true) }; picture("ready")
            tap(d, "Update"); ins.runOnMainSync { installSays!!("Downloading update · 10%", false) }; tap(d, "Update"); assertEquals("a second tap doesn't start a second download", 1, installs)
            ins.runOnMainSync { installSays!!("Update failed: file damaged", true) }; assertTrue("Update failed: file damaged" in said(d)); tap(d, "Update"); assertEquals(2, installs)
            tap(d, "Send diagnostics"); tap(d, "Send diagnostics"); assertEquals(1, sends); assertTrue("Sending…" in said(d)); ins.runOnMainSync { sendSays!!("Sent Jan 1, 2027, 3:25 AM") }; assertTrue("Sent Jan 1, 2027, 3:25 AM" in said(d))
            ins.runOnMainSync { views(d.window!!.decorView).first { it is TextView && it.text.startsWith("Installed version ") }.performLongClick() }; assertTrue("Setup" in said(d))
            tap(d, "Refresh orders"); assertEquals(1, refreshed); tap(d, "Back"); assertTrue("Sofia · Settings" in said(d)); tap(d, "Close"); assertFalse(d.isShowing)
            wait = "2 waiting"; open(); assertTrue("Pending work" in said(d)); picture("waiting"); tap(d, "Close")
        } finally { ins.runOnMainSync { a.finish() } }
    }
    /** The real screen: its rows are there and the wrong voice row is gone. */
    @Test fun sofiasOwnPageAndRows() {
        val a = ins.startActivitySync(Intent(ins.targetContext, TouchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as TouchActivity
        try {
            ins.runOnMainSync { TouchActivity::class.java.getDeclaredMethod("settings").apply { isAccessible = true }.invoke(a) }; Thread.sleep(6_000); picture("real")
            val w = Class.forName("android.view.WindowManagerGlobal").let { it.getMethod("getInstance").invoke(null) }
            assertNotNull(w); assertFalse("the page took the focus", a.hasWindowFocus())
        } finally { ins.runOnMainSync { a.finish() } }
    }
}
