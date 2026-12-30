package com.tailorshop.counter

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.tailoring24.diagnostics.OperationTrace
import org.json.JSONArray
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The two questions of remote-support-v1, "was a report asked" and "install now": looked at on the "updates" push, on opening, on leaving,
 *  and once after an update or a restart. No timer. The rules are in [ProblemReport] and [QuietInstall]. */
object Support {
    /** The counter screen answers whether something typed or chosen on it isn't saved yet (main thread). */
    interface Screen { fun unsaved(answer: (Boolean) -> Unit) }

    private val lane = Executors.newSingleThreadExecutor { r -> Thread(r, "support").apply { isDaemon = true } }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val saving = AtomicInteger()
    @Volatile private var front: Activity? = null
    @Volatile private var touchedAt = 0L
    @Volatile private var lookedAt = 0L
    private var report: ProblemReport? = null
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("support", Context.MODE_PRIVATE)

    fun touched() { touchedAt = SystemClock.elapsedRealtime() }
    fun shown(a: Activity) { front = a; touched(); a.getSystemService(NotificationManager::class.java)?.cancel(NOTICE) }
    fun hidden(a: Activity) { if (front === a) front = null }
    fun <T> saving(block: () -> T): T { saving.incrementAndGet(); try { return block() } finally { saving.decrementAndGet() } }
    private fun sending() = saving.get() > 0 || Queues.syncing.get()

    /** The "updates" push, or an opening screen (then at most once a minute). */
    fun look(ctx: Context, pushed: Boolean) {
        val c = ctx.applicationContext; val t = SystemClock.elapsedRealtime()
        if (!pushed && lookedAt != 0L && t - lookedAt < 60_000) return
        lookedAt = t; lane.execute { runCatching { both(c, evening = false) } }
    }

    /** The screen was left: the evening's report, a report still waiting, or an update held back by the screen. */
    fun left(ctx: Context) {
        val c = ctx.applicationContext
        lane.execute { runCatching { if (wanted(c) || reporter(c)?.let { it.pending() || it.due() } == true) SupportJob.schedule(c, 2_000) } }
    }

    /** A newer build was pushed: install it as before with [Updater]'s own checks, but only in a quiet moment. */
    @JvmStatic fun want(ctx: Context) { val c = ctx.applicationContext; prefs(c).edit().putBoolean("want", true).commit(); lane.execute { runCatching { attempt(c) } } }
    private fun wanted(c: Context) = prefs(c).getBoolean("want", false)

    /** True = the database wasn't reached and something still waits for it. */
    private fun both(c: Context, evening: Boolean): Boolean {
        var quiet = 0; while (sending() && quiet++ < 30) Thread.sleep(1_000)   // never beside a save
        val r = runCatching { reporter(c)?.pass(evening) }.getOrNull()
        OperationTrace.mark("sofia_support_report", "", when (r) { null -> "off"; ProblemReport.Result.SENT -> "sent"; ProblemReport.Result.LATER -> "retry"; ProblemReport.Result.WAITING -> "waiting"; else -> "empty" }, 0)
        val offer = runCatching { DirectScan.storageBuilds(c, channel())?.offer(Updater.installedVersion(c)) }.getOrNull()
        if (offer != null && offer.optBoolean("urgent", false) &&
            QuietInstall.mayTry(offer.getLong("versionCode"), prefs(c).getLong("tried", 0), prefs(c).getLong("triedMs", 0), System.currentTimeMillis())) prefs(c).edit().putBoolean("want", true).commit()
        attempt(c)
        return r == ProblemReport.Result.LATER && reporter(c)?.let { it.pending() || it.due() } == true
    }

    private val recheck = Runnable { front?.applicationContext?.let { c -> lane.execute { runCatching { attempt(c) } } } }

    private fun attempt(c: Context) {
        if (!wanted(c)) return
        waitsFor()?.let { later(c, it); return }
        val before = Updater.installedVersion(c)
        runCatching { DirectScan.storageBuilds(c, channel())?.offer(before)?.getLong("versionCode") }.getOrNull()?.let {
            prefs(c).edit().putLong("tried", it).putLong("triedMs", System.currentTimeMillis()).commit() }
        var held: QuietInstall.Wait? = null
        // "want" is cleared before the install starts: Android ends this process with it, and a failed try mustn't repeat by itself.
        val done = runCatching { Updater.checkAndInstall(c, may = { held = waitsFor(); if (held == null) prefs(c).edit().putBoolean("want", false).commit(); held == null }) }
        held?.let { later(c, it); return }
        prefs(c).edit().putBoolean("want", false).commit()
        OperationTrace.mark("sofia_support_install", "", if (done.isSuccess) "answered" else "failed", 0)
    }

    private fun waitsFor(): QuietInstall.Wait? {
        val a = front
        return QuietInstall.wait(a != null, SystemClock.elapsedRealtime() - touchedAt, a != null && unsaved(a), sending(), a is MainActivity, System.currentTimeMillis())
    }

    /** Asks the page on its own thread; no answer in 2 s, or a dialog open over it, counts as unsaved. */
    private fun unsaved(a: Activity): Boolean {
        if (a !is Screen) return false
        val said = CountDownLatch(1); var u = true
        main.post { if (!a.hasWindowFocus()) said.countDown() else a.unsaved { u = it; said.countDown() } }
        return !said.await(2, TimeUnit.SECONDS) || u
    }

    private fun later(c: Context, w: QuietInstall.Wait) {
        val ms = QuietInstall.againIn(w, SystemClock.elapsedRealtime() - touchedAt, System.currentTimeMillis())
        OperationTrace.mark("sofia_support_install", "", "waits_" + w.name.lowercase(), ms)
        main.removeCallbacks(recheck)
        if (front != null) main.postDelayed(recheck, ms) else SupportJob.schedule(c, ms, again = true)
    }

    private fun channel() = if (TabletBars.applies(Build.MODEL)) "samsung" else "phone"

    @Synchronized private fun reporter(c: Context): ProblemReport? = report ?: DirectScan.support(c)?.let { (pass, call) ->
        ProblemReport(c.filesDir, call, pass, { snapshot(c) }, c.packageName, Updater.installedVersion(c), Build.MANUFACTURER + " " + Build.MODEL).also { report = it } }

    /** Counts and yes/no only. */
    private fun snapshot(c: Context): org.json.JSONObject {
        var bad = false; val events = runCatching { OperationTrace.supportEvents() }.getOrElse { bad = true; JSONArray() }
        val f = Queues.finishes(c); val p = Queues.pickups(c); val all = f.all(); val dir = c.filesDir
        fun yes(b: Boolean) = if (b) 1L else 0L
        val m = linkedMapOf("sdk" to Build.VERSION.SDK_INT.toLong(), "waiting_saves" to f.waitingSaves().toLong(), "waiting_taps" to p.waitingTaps().toLong(),
            "finishes" to all.size.toLong(), "kept" to all.count { Finishes.isKept(it) }.toLong(), "problems" to all.count { Finishes.overviewProblem(it) }.toLong(),
            "workers" to f.workers().size.toLong(), "final" to yes(Direct.finalHeard(dir)), "google_rests" to yes(Direct.googleRests(dir)), "pickups_here" to yes(Direct.pickupsByDatabase(dir)),
            "free_mb" to dir.usableSpace / 1_000_000, "old_files" to listOf("finish-config.json", "sheet-key.json", "pickup-config.json", "update-key.json", "update-channel.json").count { File(dir, it).isFile }.toLong(),
            "update_wanted" to yes(wanted(c)))
        return ProblemReport.snapshot(events, m, f.waitingSaves() + p.waitingTaps(), System.currentTimeMillis(), bad)
    }

    private const val NOTICE = 4304
    /** After an update nobody watched: Sofia is closed, her background work goes on, the screen needs a tap. */
    fun updatedNotice(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel("sofia_updated", "Sofia was updated", NotificationManager.IMPORTANCE_LOW))
        val tap = PendingIntent.getActivity(ctx, NOTICE, Intent(ctx, TouchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        runCatching { nm.notify(NOTICE, Notification.Builder(ctx, "sofia_updated").setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Sofia updated").setContentText("Tap to open").setContentIntent(tap).setAutoCancel(true).build()) }
    }

    /** One look with the app closed. It comes again only while the database can't be reached and a report still waits. */
    class SupportJob : JobService() {
        companion object {
            private const val JOB_ID = 4303
            fun schedule(ctx: Context, delayMs: Long, again: Boolean = false) {
                val js = ctx.getSystemService(JobScheduler::class.java) ?: return
                if (!again && js.getPendingJob(JOB_ID) != null) return
                runCatching { js.schedule(SwitchDay.network(JobInfo.Builder(JOB_ID, ComponentName(ctx, SupportJob::class.java)), SwitchDay.finalHeard(ctx))
                    .setMinimumLatency(delayMs).setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).setPersisted(true).build()) }
            }
        }
        override fun onStartJob(params: JobParameters): Boolean {
            lane.execute {
                val again = runCatching { both(applicationContext, evening = true) }.getOrDefault(false)
                jobFinished(params, again)
            }
            return true
        }
        override fun onStopJob(params: JobParameters) = true
    }
}
