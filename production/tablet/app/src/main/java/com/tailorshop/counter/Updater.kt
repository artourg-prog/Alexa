package com.tailorshop.counter

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.ZoneId
import java.time.ZonedDateTime

// Wi-Fi updates (same file format as Pickups): the private Drive folder "Tailor Counter Builds"
// holds latest.json {package, versionCode, versionName, size, sha256, parts[], partSha256[]} and the
// ~4 MB pieces in parts/. The folder is shared Viewer with the phone's service account only, read with
// drive.readonly. Before installing: right package, higher version, every piece and the whole file
// match their SHA-256, and the APK is signed with the same certificate as the installed app.
// Installs without a tap once the app is its own installer (Android shows "Update?" the first time).
object Updater {
    private fun folderId(ctx:Context):String = ctx.assets.open("private-channel.json").bufferedReader().use {
        JSONObject(it.readText()).getString("folder").also { id->require(id.matches(Regex("[A-Za-z0-9_-]{10,100}"))) }
    }
    /** The home test tablet (SM-T820) has its own channel and key, placed in app storage over USB (update-channel.json
     *  {"folder": id}, update-key.json): a service account that sees only that folder, never the phone's key or channel. */
    private fun tabletFolderId(ctx:Context):String {
        val file = File(ctx.filesDir, "update-channel.json")
        if (!file.isFile) throw ChannelMissing()
        return JSONObject(file.readText()).getString("folder").also { id->require(id.matches(Regex("[A-Za-z0-9_-]{10,100}"))) }
    }
    class ChannelMissing : Exception("CHANNEL_MISSING")
    private const val SCOPE = "https://www.googleapis.com/auth/drive.readonly"
    private const val DRIVE = "https://www.googleapis.com/drive/v3/files"
    private const val TAG = "TailorCounter"
    private val shopZone: ZoneId = ZoneId.of("America/Los_Angeles")
    private const val NIGHT_HOUR = 8 // 8:00 AM shop time, well before opening at 10:45
    private const val JOB_ID = 4301

    /** Waiting "Update?" screen from Android (first Wi-Fi update only); MainActivity shows it. */
    @Volatile var confirmIntent: Intent? = null
    @Volatile var lastResult: String = ""

    /** Pure rule: install only our own package, and only a newer version. */
    fun isNewer(pkg: String, code: Long, ourPkg: String, installed: Long) = pkg == ourPkg && code > installed

    /** Pure rule: a manifest naming a device is only for that model; the tablet takes only manifests that name it, so a
     *  phone-channel build can never replace the tablet's. Phone manifests name no device, so phones behave as before. */
    fun fits(manifestDevice: String, model: String) =
        if (manifestDevice.isBlank()) !TabletBars.applies(model) else manifestDevice.equals(model, ignoreCase = true)

    fun installedVersion(ctx: Context): Long = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
    fun versionName(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    /** A failed step, named so the screen can say where the check stopped (no ids, keys or tokens). */
    class Failed(val step: String, cause: Throwable) : Exception(step, cause)

    /** Pure: the plain-words line shown for a failed check, e.g. "Update check failed at sign-in: HTTP 400". */
    fun failureText(e: Throwable): String {
        val step = (e as? Failed)?.step ?: "unknown step"
        val cause = (e as? Failed)?.cause ?: e
        val why = when {
            cause is ChannelMissing -> "tablet update channel not set up"
            cause is GoogleAuth.KeyMissing -> "phone key file missing"
            cause is java.net.UnknownHostException -> "no internet"
            cause is java.net.SocketTimeoutException -> "timed out"
            cause is OutOfMemoryError -> "not enough memory"
            cause.message?.matches(Regex("HTTP \\d{3}")) == true -> cause.message!!
            else -> cause.javaClass.simpleName
        }
        return "Update check failed at $step: $why"
    }

    private inline fun <T> step(name: String, block: () -> T): T =
        try { block() } catch (e: Failed) { throw e } catch (e: Throwable) { throw Failed(name, e) }

    /** Read only the channel manifest; no APK download, install, or business action. */
    fun peekUpdate(ctx: Context): com.tailoring24.updates.UpdateAvailability.Offer? {
        storage(ctx)?.offer(installedVersion(ctx))?.let { return com.tailoring24.updates.UpdateAvailability.Offer(it.getLong("versionCode"), it.optString("versionName")) }
        if (Direct.googleRests(ctx.filesDir)) return null   // 119: storage only while Google rests
        val tablet = TabletBars.applies(android.os.Build.MODEL)
        val folder = if (tablet) tabletFolderId(ctx) else folderId(ctx)
        val keyFile = File(ctx.filesDir, if (tablet) "update-key.json" else "sheet-key.json")
        val bearer = "Bearer ${GoogleAuth(keyFile, SCOPE).accessToken()}"
        val id = findFile(bearer, folder, "latest.json") ?: return null
        val manifest = JSONObject(String(download(bearer, id)))
        if (!fits(manifest.optString("device"), android.os.Build.MODEL) || manifest.optString("package") != ctx.packageName)
            throw IllegalStateException("Invalid update channel")
        val code = manifest.getLong("versionCode")
        require(code > 0)
        return com.tailoring24.updates.UpdateAvailability.Offer(code, manifest.optString("versionName"))
    }

    /** Network: call off the main thread. Returns a short plain-words result; throws [Failed] naming the step. */
    @Synchronized
    fun checkAndInstall(ctx: Context, may: () -> Boolean = { true }, onProgress:(String)->Unit = {}): String {
        fun progress(message:String) { done(message);onProgress(message) }
        progress("Checking for update…")
        // The shop database's storage first; Drive (below, unchanged) when it can't give a whole, checked file.
        storage(ctx)?.let { st ->
            val file = File(ctx.cacheDir, "update.apk")
            // 137: a file that waited for a quiet moment isn't downloaded twice
            if (file.isFile) st.offer(installedVersion(ctx))?.let { m -> if (file.length() == m.getLong("size") && sha256(file) == m.getString("sha256"))
                return verifyAndInstall(ctx, file, m, m.getLong("versionCode"), may, ::progress) }
            st.download(installedVersion(ctx), file) { p -> progress("Downloading update · $p%") }
                ?.let { m -> return verifyAndInstall(ctx, file, m, m.getLong("versionCode"), may, ::progress) }
            Log.d(TAG, "update: storage not used (${st.lastReason}); Drive")
        }
        if (Direct.googleRests(ctx.filesDir)) return done("No newer version in the shop's storage")   // 119: never Drive while Google rests
        val tablet = TabletBars.applies(android.os.Build.MODEL)
        val folder = step("update channel setting") { if (tablet) tabletFolderId(ctx) else folderId(ctx) }
        val keyFile = File(ctx.filesDir, if (tablet) "update-key.json" else "sheet-key.json")
        val bearer = step("sign-in") { "Bearer ${GoogleAuth(keyFile, SCOPE).accessToken()}" }
        val latestId = step("finding the update list") { findFile(bearer, folder, "latest.json") } ?: return done("No build published yet")
        val m = step("reading the update list") { JSONObject(String(download(bearer, latestId))) }
        val code = m.getLong("versionCode")
        if (!fits(m.optString("device"), android.os.Build.MODEL)) return done("Update skipped: this build is for another device")
        if (!isNewer(m.optString("package"), code, ctx.packageName, installedVersion(ctx)))
            return done("Up to date (v${versionName(ctx)})")

        progress("Downloading v${m.optString("versionName")} · 0%")
        val partsFolder = step("finding the download") { findFile(bearer, folder, "parts") } ?: return done("Update failed: no parts folder")
        val names = m.getJSONArray("parts"); val sums = m.getJSONArray("partSha256")
        val apk = File(ctx.cacheDir, "update.apk")
        var received=0L
        step("downloading") { apk.outputStream().use { out ->
            for (i in 0 until names.length()) {
                val id = findFile(bearer, partsFolder, names.getString(i)) ?: return done("Update failed: piece missing")
                val bytes = download(bearer, id)
                if (sha256(bytes) != sums.getString(i)) return done("Update failed: piece damaged")
                out.write(bytes);received+=bytes.size
                val percent=(received*100/m.getLong("size").coerceAtLeast(1)).coerceIn(0,100)
                progress("Downloading v${m.optString("versionName")} · $percent%")
            }
        } }
        return verifyAndInstall(ctx, apk, m, code, may, ::progress)
    }

    /** The checks before an install, the same for Drive and the database's storage: size, SHA-256, same app, higher number, same key. */
    private fun verifyAndInstall(ctx: Context, apk: File, m: JSONObject, code: Long, may: () -> Boolean, progress: (String) -> Unit): String {
        progress("Verifying downloaded update…")
        if (code <= installedVersion(ctx)) return done("Up to date (v${versionName(ctx)})")
        if (apk.length() != m.getLong("size") || step("verifying") { sha256(apk) } != m.getString("sha256"))
            return done("Update failed: file damaged")
        val pm = ctx.packageManager
        val info = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: return done("Update failed: not an app")
        if (info.packageName != ctx.packageName || info.longVersionCode != code) return done("Update failed: wrong app")
        val mine = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
            ?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
        val theirs = info.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
        if (mine.isNullOrEmpty() || mine != theirs) return done("Update failed: different signature")

        if (!may()) return done("Update ready; it waits for a quiet moment")   // 137: asked right before the install, never earlier
        progress("Installing v${m.optString("versionName")}…")
        step("installing") { install(ctx, apk) }
        return done("Installing v${m.optString("versionName")}…")
    }

    /** The database's storage for updates, or null when this build has no database address. */
    private fun storage(ctx: Context): StorageBuilds? = DirectScan.storageBuilds(ctx, if (TabletBars.applies(android.os.Build.MODEL)) "samsung" else "phone")

    /** Private service configuration travels through the same authenticated read-only channel. */
    fun intentConfig(ctx:Context):JSONObject? {
        if (Direct.googleRests(ctx.filesDir)) return null   // 119: the kept copy stays in use
        val bearer="Bearer ${GoogleAuth(File(ctx.filesDir,"sheet-key.json"),SCOPE).accessToken()}"
        val id=findFile(bearer,folderId(ctx),"intent-config.json") ?: return null
        val bytes=download(bearer,id)
        require(bytes.size<=4096)
        return JSONObject(String(bytes))
    }

    fun tabletFinishConfig(ctx: Context): JSONObject? {
        if (Direct.googleRests(ctx.filesDir)) return null   // 119: never Drive while Google rests
        val folder = tabletFolderId(ctx)
        val bearer = "Bearer ${GoogleAuth(File(ctx.filesDir, "update-key.json"), SCOPE).accessToken()}"
        val id = findFile(bearer, folder, "tablet-finish-config.json") ?: return null
        val bytes = download(bearer, id)
        require(bytes.size <= 4096)
        return JSONObject(bytes.toString(Charsets.UTF_8))
    }

    private fun done(s: String): String { lastResult = s; Log.d(TAG, "update: $s"); return s }

    private fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            // Android 12+ only: on Android 11 (the SM-T820) calling it stopped every install with NoSuchMethodError.
            if (android.os.Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val result = PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallResult::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            s.commit(result.intentSender)
        }
    }

    private fun findFile(bearer: String, parent: String, name: String): String? {
        val q = URLEncoder.encode("'$parent' in parents and name = '$name' and trashed = false", "UTF-8")
        val body = String(GoogleAuth.http("$DRIVE?q=$q&orderBy=modifiedTime%20desc&fields=files(id)", null, bearer))
        val files = JSONObject(body).optJSONArray("files") ?: return null
        return if (files.length() == 0) null else files.getJSONObject(0).getString("id")
    }

    private fun download(bearer: String, id: String) = GoogleAuth.http("$DRIVE/$id?alt=media", null, bearer, 30_000)

    /** Streams the file: the whole APK is ~160 MB, too big to hold in memory at once. */
    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 16)
        f.inputStream().use { while (true) { val n = it.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    // ---- the install job: any network (118) ----

    /** 116 (Art 8197766186: no timers): the 8 AM install alarm is gone; the database's "updates" push and the look on opening
     *  take its place. Cancels the alarm an older version set (same request code), so nothing wakes the device for it. */
    fun scheduleNight(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(PendingIntent.getBroadcast(ctx, 2, Intent(ctx, NightAlarm::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }

    fun runJobSoon(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        // 118: Wi-Fi or mobile data (Art 8200192790)
        // 120 (finding 1): after the final word any network with internet; the shop's storage answers or it doesn't
        js.schedule(SwitchDay.network(JobInfo.Builder(JOB_ID, ComponentName(ctx, UpdateJob::class.java)), SwitchDay.finalHeard(ctx)).build())
    }

    class NightAlarm : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) { scheduleNight(ctx) } // 116: an old alarm only cancels itself
    }

    class UpdateJob : JobService() {
        override fun onStartJob(params: JobParameters): Boolean {
            Thread {
                try { checkAndInstall(applicationContext) } catch (e: Throwable) { done(failureText(e)) }
                jobFinished(params, false)
            }.start()
            return true
        }
        override fun onStopJob(params: JobParameters) = false
    }

    class InstallResult : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    confirmIntent = if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    done("Tap Update to install (first time only)")
                }
                PackageInstaller.STATUS_SUCCESS -> done("Updated")
                else -> done("Update failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: status}")
            }
        }
    }

    /** After an update or a reboot: keep the night check, and bring the counter screen back. */
    class Restart : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            scheduleNight(ctx)
            Support.SupportJob.schedule(ctx, 8_000) // 137: one look with the app closed (a report asked for, "install now")
            Support.NightJob.plan(ctx)
            if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Support.updatedNotice(ctx)
            QueueJob.schedule(ctx, 5_000) // finish any saved work / pickup taps left from before the restart or update
            if(!ctx.getSharedPreferences("power",Context.MODE_PRIVATE).getBoolean("tapToTalk",true))
                Wake.schedule(ctx, System.currentTimeMillis() + 3_000, 3)
        }
    }
}
