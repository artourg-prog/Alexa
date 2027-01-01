package com.tailorshop.counter

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** settings-same-v1 (Art, 2027-01-01), the same words in every program: version and install date, then tiles, as in Receipts. What a device needs once, or only a builder
 *  asks for, is behind a long press on the version. */
class SettingsPage(private val activity: Activity, private val acts: Acts) {
    interface Acts {
        /** What waits on this device in plain words, or "" when nothing does. */
        fun waiting(): String
        fun showWaiting()
        /** Looks for a newer version, off the main thread; [shown] on the main thread. Downloads nothing. */
        fun look(shown: (String, Boolean) -> Unit)
        /** A newer version already known, as [look] would show it, or null. */
        fun known(): String?
        /** [shown] with each step; true with the last one. */
        fun install(shown: (String, Boolean) -> Unit)
        fun lastSent(): String
        fun send(shown: (String) -> Unit)
        /** The rows behind the long press: name, a line about it, what it does. */
        fun setup(): List<Triple<String, String, () -> Unit>>
    }

    companion object {
        private fun f(pattern: String, ms: Long) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("America/Los_Angeles") }.format(Date(ms))
        /** Shop time, as in every program: "Jan 1, 2027, 4:10 AM". */
        fun moment(ms: Long): String = f("MMM d, yyyy, h:mm a", ms)
        fun head(version: String, installed: Long): String = "Installed version $version\nInstalled ${moment(installed)}"
        const val CHECKING = "Checking…"
        const val UP_TO_DATE = "Up to date"
        const val NO_ANSWER = "Couldn't check. Tap to try again."
        const val READY = "A new version is ready. Tap to install it."
    }

    private val look = SettingsLook(activity, false)
    private val dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar)
    private fun show(page: LinearLayout) {
        val scroll = page.parent as View
        // The page is drawn under the status and navigation bars (Android 15+): keep its words clear of them.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()); v.setPadding(b.left, b.top, b.right, b.bottom); insets }
        dialog.setContentView(scroll); scroll.requestApplyInsets()
    }
    private fun line(tile: LinearLayout, words: String) { (tile.getChildAt(2) as TextView).text = words; tile.contentDescription = "${(tile.getChildAt(1) as TextView).text}. $words" }

    fun open(): Dialog { first(); TabletBars.show(dialog); return dialog }

    private fun first() {
        val page = look.page(); look.title(page, "Sofia · Settings")
        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        look.version(page, head(Updater.versionName(activity), info.lastUpdateTime)).setOnLongClickListener { setup(); true }

        var busy = false
        lateinit var update: LinearLayout
        fun say(words: String, newer: Boolean) { line(update, words); look.mark(update, newer) }
        fun check() { busy = true; if (acts.known() == null) say(CHECKING, false); acts.look { words, newer -> busy = false; say(words, newer) } }
        update = look.tile(page, R.drawable.ic_set_update, "Update", "", true) {
            if (!busy) { if (acts.known() == null) check() else { busy = true; acts.install { words, done -> if (done) busy = false; line(update, words) } } } }
        acts.known()?.let { say(it, true) }
        check()

        lateinit var send: LinearLayout; var sending = false
        send = look.tile(page, R.drawable.ic_set_send, "Send diagnostics", acts.lastSent(), acts.waiting().isEmpty()) {
            if (!sending) { sending = true; line(send, "Sending…"); acts.send { words -> sending = false; line(send, words) } } }
        line(send, acts.lastSent())
        // Sofia's own messages send a person to "Pending work in Settings": there while something waits, not otherwise.
        acts.waiting().takeIf { it.isNotEmpty() }?.let { w ->
            line(look.tile(page, R.drawable.ic_set_report, "Pending work", w, false) { acts.showWaiting() }, w) }
        look.button(page, "Close") { dialog.dismiss() }
        show(page)
    }

    private fun setup() {
        val page = look.page(); look.title(page, "Setup")
        acts.setup().forEach { (name, about, act) -> look.item(page, name, about) { act() } }
        look.button(page, "Back") { first() }
        show(page)
    }
}
