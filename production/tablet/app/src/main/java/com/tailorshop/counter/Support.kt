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
 *  once after an update or a restart, and once a night. No repeating job. The rules are in [ProblemReport], [QuietInstall] and [Ask]. */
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
        lookedAt = t
        // Written down and planned before anything is asked: left within seconds, Android stops the look below, and the job asks (8239977402).
        if (pushed) { setAsk(c, Ask(Ask.PUSH, System.currentTimeMillis())); SupportJob.schedule(c, Ask.JOB_AFTER_MS, again = true) }
        NightJob.plan(c)
        lane.execute { runCatching { both(c, evening = false, byJob = false) } }
    }

    /** The screen was left: the evening's report, a report still waiting, or an update held back by the screen. */
    fun left(ctx: Context) {
        val c = ctx.applicationContext
        if (ask(c).open || wanted(c)) SupportJob.schedule(c, 2_000)   // here, not on the lane: a look or an install stopped half way still holds that
        lane.execute { runCatching { if (wanted(c) || reporter(c)?.let { it.pending() || it.due() } == true) SupportJob.schedule(c, 2_000) } }
    }

    /** A newer build was pushed: install it as before with [Updater]'s own checks, but only in a quiet moment. */
    @JvmStatic fun want(ctx: Context) { val c = ctx.applicationContext; if (Ask.triedSince(prefs(c).getLong("pushMs", 0), prefs(c).getLong("triedMs", 0))) return; prefs(c).edit().putBoolean("want", true).putInt("wantTries", 0).commit(); lane.execute { runCatching { attempt(c) } } }
    private fun wanted(c: Context) = prefs(c).getBoolean("want", false)

    @Synchronized private fun ask(c: Context) = prefs(c).let { Ask(it.getInt("ask", 0), it.getLong("askAt", 0), it.getInt("askTries", 0)) }
    @Synchronized private fun setAsk(c: Context, a: Ask) { prefs(c).edit().putInt("ask", a.kind).putLong("askAt", a.at).putInt("askTries", a.tries).also { if (a.pushed) it.putLong("pushMs", a.at) }.commit() }
    @Synchronized private fun asked(c: Context, seen: Ask, answered: Boolean, byJob: Boolean): Ask = ask(c).after(seen, answered, byJob).also { setAsk(c, it) }

    /** True = the database wasn't reached and something still waits for it. */
    private fun both(c: Context, evening: Boolean, byJob: Boolean): Boolean {
        val seen = ask(c)
        var quiet = 0; while (sending() && quiet++ < 30) Thread.sleep(1_000)   // never beside a save
        val r = runCatching { reporter(c)?.pass(evening) }.getOrNull()
        OperationTrace.mark("sofia_support_report", "", when (r) { null -> "off"; ProblemReport.Result.SENT -> "sent"; ProblemReport.Result.LATER -> "retry"; ProblemReport.Result.WAITING -> "waiting"; else -> "empty" }, 0)
        val said = runCatching { DirectScan.storageBuilds(c, channel())?.offer(Updater.installedVersion(c)) }; val offer = said.getOrNull()
        val tried = prefs(c).getLong("triedMs", 0)
        if (offer != null && (seen.pushed && !Ask.triedSince(seen.at, tried) || offer.optBoolean("urgent", false) &&
            QuietInstall.mayTry(offer.getLong("versionCode"), prefs(c).getLong("tried", 0), tried, System.currentTimeMillis()))) prefs(c).edit().putBoolean("want", true).commit()
        val left = asked(c, seen, answered = said.isSuccess && r != ProblemReport.Result.LATER, byJob = byJob)
        if (!byJob && !left.open) SupportJob.cancel(c)   // answered here: its job isn't needed ([attempt] and [left] plan their own)
        attempt(c)
        return left.open || r == ProblemReport.Result.LATER && reporter(c)?.let { it.pending() || it.due() } == true
    }

    private val recheck = Runnable { front?.applicationContext?.let { c -> lane.execute { runCatching { attempt(c) } } } }

    private fun attempt(c: Context) {
        if (!wanted(c)) return
        waitsFor()?.let { later(c, it); return }
        val said = runCatching { DirectScan.storageBuilds(c, channel())?.offer(Updater.installedVersion(c))?.getLong("versionCode") }; val code = said.getOrNull()
        var held: QuietInstall.Wait? = null; var began = false
        // "want" is cleared before the install starts: Android ends this process with it, and a failed try mustn't repeat by itself.
        fun tried() = prefs(c).edit().putBoolean("want", false).putInt("wantTries", 0).also { if (code != null) it.putLong("tried", code).putLong("triedMs", System.currentTimeMillis()) }.commit()
        val done = runCatching { Updater.checkAndInstall(c, may = { held = waitsFor(); if (held == null) { began = true; tried() }; held == null }) }
        held?.let { later(c, it); return }
        // Cut off before the install began (Sofia was left during the download, the connection went): still wanted, a few times.
        val n = prefs(c).getInt("wantTries", 0) + 1
        if (QuietInstall.cutOff(began, said.isSuccess, code != null, n)) {
            prefs(c).edit().putInt("wantTries", n).commit(); OperationTrace.mark("sofia_support_install", "", "cut_off", n.toLong()); again(c, n * 60_000L); return
        }
        if (!began) tried()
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
        again(c, ms)
    }
    private fun again(c: Context, ms: Long) {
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
            // Planning a job under the ID of one that runs would stop it, and Android then cuts its connection: noted here, planned when it ends.
            private var running: JobParameters? = null; private var next: Long? = null
            @Synchronized private fun begins(p: JobParameters) { running = p; next = null }
            @Synchronized private fun ends(p: JobParameters): Long? { if (running === p) running = null; return next.also { next = null } }
            @Synchronized fun cancel(ctx: Context) { next = null; if (running == null) ctx.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
            @Synchronized fun schedule(ctx: Context, delayMs: Long, again: Boolean = false) {
                if (running != null) { next = minOf(next ?: delayMs, delayMs); return }
                val js = ctx.getSystemService(JobScheduler::class.java) ?: return
                if (!again && js.getPendingJob(JOB_ID) != null) return
                runCatching { js.schedule(SwitchDay.network(JobInfo.Builder(JOB_ID, ComponentName(ctx, SupportJob::class.java)), SwitchDay.finalHeard(ctx))
                    .setMinimumLatency(delayMs).setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).setPersisted(true).build()) }
            }
        }
        override fun onStartJob(params: JobParameters): Boolean {
            begins(params)
            lane.execute {
                val again = runCatching { both(applicationContext, evening = true, byJob = true) }.getOrDefault(false)
                val more = ends(params); jobFinished(params, again)
                if (more != null && !again) schedule(applicationContext, more, again = true)
            }
            return true
        }
        override fun onStopJob(params: JobParameters): Boolean { ends(params); return true }
    }

    /** One look a night, so nothing waits for somebody to open Sofia: a report asked for, "install now", the day's own report. One job for one
     *  night; it plans the next. Not reached: [SupportJob] asks again, at most [Ask.TRIES] times. */
    class NightJob : JobService() {
        companion object {
            private const val JOB_ID = 4305
            fun plan(ctx: Context, delayMs: Long = Ask.nightIn(System.currentTimeMillis()), again: Boolean = false) {
                val js = ctx.getSystemService(JobScheduler::class.java) ?: return
                if (!again && js.getPendingJob(JOB_ID) != null) return
                runCatching { js.schedule(SwitchDay.network(JobInfo.Builder(JOB_ID, ComponentName(ctx, NightJob::class.java)), SwitchDay.finalHeard(ctx))
                    .setMinimumLatency(delayMs).setPersisted(true).build()) }
            }
        }
        override fun onStartJob(params: JobParameters): Boolean {
            val c = applicationContext; val wait = Ask.eveningIn(System.currentTimeMillis())
            if (wait > 0) { plan(c, wait, again = true); return false }
            lane.execute {
                OperationTrace.mark("sofia_support_night", "", "look", 0)
                synchronized(Support) { if (!ask(c).open) setAsk(c, Ask(Ask.NIGHT, System.currentTimeMillis())) }
                if (runCatching { both(c, evening = true, byJob = true) }.getOrDefault(true)) SupportJob.schedule(c, 60_000)
                jobFinished(params, false); plan(c, again = true)
            }
            return true
        }
        override fun onStopJob(params: JobParameters) = true
    }
}
