package com.tailorshop.counter

import android.app.job.JobInfo
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.File

/**
 * 120 (Receipts Mac 8210573128, Sofia Mac's Google-off day 8210566571): what changes on this device once the shop's database
 * has the final word, as last heard on an order-list read ([Direct.FINAL_FILE]). Before it, everything is as in 119.
 *  - Finding 1: Android calls a network "validated" only when Google's own check answers. A router that blocks Google makes
 *    every network unvalidated, and Android then holds jobs that ask for NETWORK_TYPE_ANY. After the final word the shop's
 *    server decides: any network with internet is tried, and the request itself says whether the database is reachable.
 *  - Findings 5–7: no asking on a timer. The work is looked at on a save, a push, when the screen opens and when the push
 *    connection comes back (Art 8197766186); the background job asks again only while the database itself can't be reached.
 */
object SwitchDay {
    @JvmStatic fun finalHeard(dir: File?): Boolean = dir != null && Direct.finalHeard(dir)
    @JvmStatic fun finalHeard(ctx: Context): Boolean = finalHeard(ctx.applicationContext.filesDir)

    /** Internet; validated by Google's check too unless the final word was heard. */
    @JvmStatic fun online(ctx: Context): Boolean {
        val m = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val n = m.getNetworkCapabilities(m.activeNetwork) ?: return false
        return online(n.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET), n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), finalHeard(ctx))
    }
    fun online(internet: Boolean, validated: Boolean, finalWord: Boolean): Boolean = internet && (validated || finalWord)

    /** A job's network: as before (any validated network) until the final word, then any network with internet. */
    fun network(b: JobInfo.Builder, finalWord: Boolean): JobInfo.Builder =
        if (!finalWord) b.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        else b.setRequiredNetwork(internetOnly())

    fun internetOnly(): NetworkRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED).build()

    /** Whether a screen or timer may ask the network about waiting work. After the final word only a save, a push, an opening
     *  screen or a returning connection does ([Reason.TIMER] never). */
    enum class Reason { TIMER, SAVE, PUSH, OPEN }
    fun mayAsk(reason: Reason, finalWord: Boolean): Boolean = !finalWord || reason != Reason.TIMER

    /** The background job, after a pass: again only while work waits and, after the final word, only while the database
     *  itself could not be reached (then the job's network condition is the "connection returns"). */
    fun jobAgain(unfinished: Boolean, finalWord: Boolean, databaseUnreached: Boolean): Boolean =
        unfinished && (!finalWord || databaseUnreached)
}
