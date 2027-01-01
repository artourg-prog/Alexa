package com.tailorshop.counter

import android.content.Context
import android.os.Build
import com.tailoring24.diagnostics.OperationTrace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Settings → "Send diagnostics" (settings-same-v1): one [ProblemReport] now, because somebody tapped. Nothing here runs by itself. */
object Diagnostics {
    private var report: ProblemReport? = null

    /** Null when this build has no database address. */
    @Synchronized private fun reporter(c: Context): ProblemReport? = report ?: DirectScan.support(c)?.let { (pass, call) ->
        ProblemReport(c.filesDir, call, pass, { snapshot(c) }, c.packageName, Updater.installedVersion(c), Build.MANUFACTURER + " " + Build.MODEL).also { report = it } }

    fun lastSent(ctx: Context): Long = reporter(ctx.applicationContext)?.lastSent() ?: 0L

    /** Network: off the main thread. The words for the tile. */
    fun send(ctx: Context, at: (Long) -> String): String {
        val r = reporter(ctx.applicationContext)
        val result = r?.sendNow()
        OperationTrace.mark("sofia_settings_report", "", when (result) { null -> "off"; ProblemReport.Result.SENT -> "sent"; ProblemReport.Result.LATER -> "retry"; ProblemReport.Result.WAITING -> "waiting"; else -> "empty" }, 0)
        return words(result, r?.lastSent() ?: 0L, at)
    }

    /** Pure. "Sent" only when the database has every part. */
    fun words(result: ProblemReport.Result?, last: Long, at: (Long) -> String): String = when (result) {
        ProblemReport.Result.SENT -> "Sent ${at(last)}"
        ProblemReport.Result.LATER -> "Not sent: no connection. Tap to try again."
        ProblemReport.Result.WAITING -> "Not sent: the shop's database didn't accept this device."
        ProblemReport.Result.NOTHING -> "Not sent. Tap to try again."
        null -> "Not available on this device."
    }
    fun lastLine(last: Long, at: (Long) -> String): String = if (last <= 0) "Not sent yet" else "Last sent ${at(last)}"

    /** Counts and yes/no only, as 137's. */
    private fun snapshot(c: Context): JSONObject {
        var bad = false; val events = runCatching { OperationTrace.supportEvents() }.getOrElse { bad = true; JSONArray() }
        val f = Queues.finishes(c); val p = Queues.pickups(c); val all = f.all(); val dir = c.filesDir
        fun yes(b: Boolean) = if (b) 1L else 0L
        val m = linkedMapOf("sdk" to Build.VERSION.SDK_INT.toLong(), "waiting_saves" to f.waitingSaves().toLong(), "waiting_taps" to p.waitingTaps().toLong(),
            "finishes" to all.size.toLong(), "kept" to all.count { Finishes.isKept(it) }.toLong(), "problems" to all.count { Finishes.overviewProblem(it) }.toLong(),
            "workers" to f.workers().size.toLong(), "final" to yes(Direct.finalHeard(dir)), "google_rests" to yes(Direct.googleRests(dir)), "pickups_here" to yes(Direct.pickupsByDatabase(dir)),
            "free_mb" to dir.usableSpace / 1_000_000, "old_files" to listOf("finish-config.json", "sheet-key.json", "pickup-config.json", "update-key.json", "update-channel.json").count { File(dir, it).isFile }.toLong())
        return ProblemReport.snapshot(events, m, f.waitingSaves() + p.waitingTaps(), System.currentTimeMillis(), bad)
    }
}
