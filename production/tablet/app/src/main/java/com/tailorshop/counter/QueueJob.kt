package com.tailorshop.counter

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

// Saved work and pickup taps finish while Sofia is in the background, the screen is off, or after a restart (owner
// 11-03: Save returns home at once). Android runs this job when a network is available; it sends/asks once per run
// with the same durable ids (nothing new is created here) and schedules itself again while anything is unfinished.
/** One copy of each durable queue per process: the screens and the background job never hold two copies of the same
 *  file (two copies would overwrite each other's progress). [syncing] keeps one send/ask pass at a time. */
object Queues {
    @Volatile private var f: Finishes? = null
    @Volatile private var p: Pickups? = null
    @Volatile private var l: FindLog? = null
    val syncing = java.util.concurrent.atomic.AtomicBoolean(false)
    val workPriority = WorkPriority()
    @Synchronized fun finishes(ctx: Context): Finishes = f ?: Finishes(ctx.applicationContext.filesDir, direct = DirectScan.start(ctx), reads = DirectScan.reads(ctx)).also { f = it }
    @Synchronized fun pickups(ctx: Context): Pickups = p ?: Pickups(ctx.applicationContext.filesDir, reads = DirectScan.reads(ctx)).also { p = it }   // 113: 035 first
    @Synchronized fun findLog(ctx: Context): FindLog = l ?: FindLog(ctx.applicationContext.filesDir).also { l = it }

    fun syncPass(finishes: Finishes, pickups: Pickups): Pair<List<Finishes.Item>, Pickups.Outcome> {
        val progress = mutableListOf<Finishes.Item>()
        var picked = Pickups.Outcome(emptyList(), emptyList(), emptyList(), false)
        workPriority.run({ id, yield ->
            runCatching { progress += finishes.sync(id, yield) }
                .onFailure { com.tailoring24.diagnostics.OperationTrace.mark("sofia_finish_sync", "", "failed", 0) }
        }, { yield ->
            runCatching { picked = pickups.sync(yield) }
                .onFailure { com.tailoring24.diagnostics.OperationTrace.mark("sofia_pickup_sync", "", "failed", 0) }
        })
        // 114: then this tablet's count of waiting saves into the database (016), so it answers carefully while any wait here
        runCatching { finishes.reportWaiting(BuildConfig.VERSION_NAME, pickups.waitingTaps()) }
        return progress to picked
    }

    /** One gated drain of [syncPass] (see [WorkPriority.drain]); false when another pass already holds the gate. */
    fun syncGated(finishes: Finishes, pickups: Pickups, onProgress: (List<Finishes.Item>) -> Unit = {}): Boolean =
        workPriority.drain(syncing) { onProgress(syncPass(finishes, pickups).first) }
}

class QueueJob : JobService() {
    companion object {
        private const val JOB_ID = 4302

        /** Queue a run (no-op when one is already waiting). Off-network it waits for the network, after a short delay. */
        fun schedule(ctx: Context, delayMs: Long = 3_000, fromTheJob: Boolean = false) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            // 120: the job asking for its own next run is never "already waiting": right after jobFinished Android may still
            // list the finished run as pending, and the next run was then never scheduled (seen on the Google-off emulator)
            if (!fromTheJob && js.getPendingJob(JOB_ID) != null) return
            runCatching {
                // 120 (finding 1): after the final word any network with internet, not only one Google's check validated
                js.schedule(SwitchDay.network(JobInfo.Builder(JOB_ID, ComponentName(ctx, QueueJob::class.java)), SwitchDay.finalHeard(ctx)).setMinimumLatency(delayMs)
                    .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).setPersisted(true).build())
            }.onFailure { Log.d("TailorCounter", "queue job not scheduled: ${it.javaClass.simpleName}") }
        }

        /** Immediately again only when THIS job ran a pass and work is still latched. When another (foreground) pass
         *  held the gate, that holder takes the latched work itself; rescheduling at 0 would only spin while it runs. */
        fun retryDelay(ran: Boolean, waiting: Boolean, fresh: Boolean = false): Long = if (ran && waiting) 0L else if (fresh) 10_000L else 60_000L

        /** Anything still to send or confirm in the two durable queues. */
        fun unfinished(finishes: Finishes, pickups: Pickups): Boolean =
            finishes.all().any { (it.scan !in Finishes.SCAN_FINAL || Finishes.reportPending(it) || it.sendSms && it.sms !in Finishes.SMS_FINAL) &&
                !(it.scan == "UNVERIFIED" && it.createdMs < System.currentTimeMillis() - 24 * 3600_000L) } ||
                pickups.pending().any { pickups.latest(it)?.status !in Pickups.DONE }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            var again = false; var ran = false; var fresh = false
            try {
                val finishes = Queues.finishes(this); val pickups = Queues.pickups(this)
                ran = runCatching { Queues.syncGated(finishes, pickups) }
                    .onFailure { com.tailoring24.diagnostics.OperationTrace.mark("sofia_finish_sync", "", "failed", 0) }.getOrDefault(true)
                Queues.findLog(this).settleTaps({ e -> pickups.latest(e.receipt, e.txn) }) // before a settled tap ages out of its queue
                // 120 (findings 5–7): after the final word, again only while the database itself can't be reached
                again = SwitchDay.jobAgain(unfinished(finishes, pickups), SwitchDay.finalHeard(this), finishes.databaseDown() || pickups.databaseDown())
                fresh = finishes.freshUnfinished()
                com.tailoring24.diagnostics.OperationTrace.mark("sofia_background_queue", "", if (again) "still_pending" else "empty", 0)
            } catch (e: Throwable) { again = true; Log.d("TailorCounter", "queue job: ${e.javaClass.simpleName}") }
            jobFinished(params, false)
            if (again) schedule(applicationContext, retryDelay(ran, Queues.workPriority.waiting(), fresh), fromTheJob = true)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters) = true // stopped by Android: run again later
}
