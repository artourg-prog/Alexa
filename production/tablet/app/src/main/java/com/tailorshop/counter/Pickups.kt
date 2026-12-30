package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

// "Picked up" requests to the Pickups web app (format agreed with Pickups — Mac, Pickups-Builder PR #2).
// The phone never writes to the sheet: it posts one receipt # per request with its own phone-only key,
// and the tablet applies it only when exactly one active order has that number.
//
// Safety rules (owner-approved pickup-safety task, reviewed):
// - Nothing unconfirmed is ever dropped: offline, restarts and updates keep the queue. Unsent taps are
//   retried with the SAME request id. A tap not sent within 24 h is never sent late (the tablet would
//   refuse it as too old): it becomes NEEDS_CHECK.
// - Only an answer from the tablet (APPLIED / ALREADY_PICKED_UP) or a person tapping "Checked" settles a
//   tap. A receipt leaving the pickup list is NOT taken as proof.
// - Sent but no answer for 30 min: shown for checking, still asked about under the same id.
// - The screen says what is true: saved on the phone / sent, waiting / confirmed by the tablet.
// - A new tap is never sent until it (with its request id) is saved in the queue file: a tap whose save
//   failed stays on the phone, is shown as NOT saved, and is sent only after a later save succeeds.
// - The queue file is written then swapped in; a failed write keeps the last good file and shows a
//   warning. A file that can't be read is set aside (never overwritten) and a warning stays on screen
//   until someone confirms they checked the tablet.
// pickup-config.json ({"url": …, "secret": …}) is put in app storage over USB by set-pickup-key-on-fold.sh
// (called from Pickups' phone-key.sh), never in git or the APK.
class Pickups(
    private val dir: File,
    private val replace: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    private val poster: ((String, JSONObject) -> JSONObject)? = null, // tests: a fake server
    private val reads: Direct? = null, // 035: the shop's database decides a Picked up tap; the Pickups web app only when it certainly didn't save
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // durable = this exact record (with its id) is in the queue file; not stored, true for everything read back.
    // txn = the Txn of the row the person tapped (Pickups 25a539c), fixed when the tap is made and sent on every retry;
    // "" for a tap made without one (column absent, or saved by 0.56): never given one later.
    data class Req(val id: String, val receipt: String, val at: Long, var sent: Boolean = false, var status: String = "",
                   var resolved: Boolean = false, var sentAt: Long = 0L, var durable: Boolean = false, val txn: String = "",
                   val shown: String = "",   // shown = the recorded spelling when it differs; only the plain number is sent
                   // 113: where the tap went, as the ready text: "" not yet; "db?" about to ask the database (written first); "db" it may
                   // have it, asked there only; "google" the database certainly didn't save it (its switch is off): Pickups' web app, as before.
                   var via: String = "") {
        fun number() = shown.ifEmpty { receipt }
        /** This tap is about that row: same number, and the same Txn whenever both are known (number only otherwise). */
        fun about(receipt: String, txn: String) = this.receipt == Lookup.digits(receipt) && (this.txn.isEmpty() || txn.isEmpty() || this.txn == txn)
    }

    /** What one sync found, for short messages: newly sent, confirmed by the tablet, needing a person, key refused. */
    data class Outcome(val sent: List<Req>, val confirmed: List<Req>, val problems: List<Req>, val denied: Boolean)

    companion object {
        // Final answers (Pickups API 5c50055) plus the phone's own NEEDS_CHECK.
        val DONE = setOf("APPLIED", "ALREADY_PICKED_UP")                                          // settled by the tablet
        val UNRESOLVED = setOf("NOT_FOUND", "AMBIGUOUS", "EXPIRED", "BAD_REQUEST", "NEEDS_CHECK") // a person must check
        val FINAL = DONE + UNRESOLVED
        const val DAY_MS = 24 * 3600_000L
        const val NO_ANSWER_MS = 30 * 60_000L // the tablet applies within ~15 min
        const val STATUS_BATCH = 20           // ids per pickupStatus call (the server caps open requests at 20)
        private const val TIMEOUT_MS = 10_000

        /** pickupRequest reply -> new status for the request, or null to keep it unsent and retry (FULL, network). */
        /** 035's answer to a pickup tap, in this queue's states. Anything else is for a person to check, never taken as picked up. */
        fun tapState(result: String): String = when (result) {
            "PICKED_UP" -> "APPLIED"
            "ALREADY" -> "ALREADY_PICKED_UP"
            "BAD_REQUEST" -> "BAD_REQUEST"
            else -> "NEEDS_CHECK"   // NOT_READY, STALE, anything new
        }

        fun afterRequest(result: String): String? = when (result) {
            "QUEUED", "ALREADY" -> "QUEUED"
            "BAD_REQUEST" -> "BAD_REQUEST"
            else -> null // FULL / DENIED / anything new: keep, try again later
        }

        /**
         * Once a minute: a tap that never reached the server within 24 h becomes NEEDS_CHECK (never sent late,
         * never dropped); only settled or person-checked records older than 24 h are removed. Returns the new NEEDS_CHECKs.
         */
        fun housekeep(reqs: MutableList<Req>, now: Long, late: Boolean = false): List<Req> {
            // 124 (PR #38 8211930629): once the database decides pickups, it judges a late tap itself (ALREADY_PICKED_UP, never twice),
            // so a tap bound to its order is never left behind for its age: one the phone set aside after 24 h is sent there now.
            // (An unsent NEEDS_CHECK is only ever the phone's own: Google's pickupRequest answers QUEUED or BAD_REQUEST.) A tap without
            // an order ID can't go to the database and is still set aside after 24 h.
            if (late) reqs.filter { !it.sent && it.status == "NEEDS_CHECK" && it.txn.isNotEmpty() }.forEach { it.status = "" }
            val flagged = reqs.filter { !it.sent && it.status !in FINAL && now - it.at > DAY_MS && !(late && it.txn.isNotEmpty()) }
            flagged.forEach { it.status = "NEEDS_CHECK" }
            reqs.removeAll { now - it.at > DAY_MS && (it.status in DONE || (it.resolved && it.status in FINAL)) }
            return flagged
        }

        /** Shown for a person to check: an unresolved answer, or sent with no answer for 30 min. */
        fun needsCheck(r: Req, now: Long) = !r.resolved &&
            (r.status in UNRESOLVED || (r.sent && r.status !in FINAL && now - r.sentAt > NO_ANSWER_MS))

        fun batches(ids: List<String>): List<List<String>> = ids.chunked(STATUS_BATCH)

        /** The truthful line under a receipt the phone has a tap for. */
        fun stateText(r: Req): String = when {
            r.status == "APPLIED" -> "Picked up — confirmed by the tablet"
            r.status == "ALREADY_PICKED_UP" -> "Already picked up on the tablet"
            !r.durable -> "Picked up NOT saved on the phone — mark it on the tablet"
            r.resolved -> "Picked up — checked on the tablet by staff"
            r.status in UNRESOLVED -> "Picked up NOT confirmed — check on the tablet"
            r.sent -> "Picked up — sent, waiting for the tablet"
            else -> "Picked up — saved on the phone, not sent yet"
        }

        /** Text for something a person must check. */
        fun problemText(receipt: String, status: String): String = when (status) {
            "ALREADY_PICKED_UP" -> "#$receipt: already picked up"
            "NOT_FOUND" -> "#$receipt: not found on the tablet — mark it on the tablet"
            "AMBIGUOUS" -> "#$receipt: more than one order with that number — mark it on the tablet"
            "BAD_REQUEST" -> "#$receipt: not marked — check on the tablet"
            "NEEDS_CHECK" -> "#$receipt: not sent in time — check on the tablet"
            "EXPIRED" -> "#$receipt: too old — mark it on the tablet"
            else -> "#$receipt: sent, the tablet hasn't answered — check on the tablet"
        }
    }

    private val configFile = File(dir, "pickup-config.json")
    private val queueFile = File(dir, "pickup-queue.json")
    private val tmpFile = File(dir, "pickup-queue.tmp")
    private val recoveryFlag = File(dir, "pickup-recovery-needed")
    private val reqs = mutableListOf<Req>()
    @Volatile private var saveFailed = false
    private var queueBlocked = false // unreadable file couldn't be set aside: never write over it

    init { load() }

    /** 135: after the final word the shop's database takes the taps; the web app's file is needed only while Google decides. */
    fun configured() = configFile.isFile || databaseEnough()
    private fun databaseEnough() = reads?.let { it.on() && it.finalHeard() } == true
    /** 120: the last database call failed less than a minute ago (QueueJob asks again only then, after the final word). */
    fun databaseDown(): Boolean = reads?.let { it.on() && it.down() } == true

    /** A warning that must stay on screen, or null. */
    fun warning(): String? = when {
        recoveryFlag.isFile -> "The phone's pickup list couldn't be read — check today's pickups on the tablet. Tap when checked."
        saveFailed -> "The phone can't save Picked up taps — mark pickups on the tablet."
        else -> null
    }

    fun acknowledgeRecovery() { recoveryFlag.delete() }

    /** Receipts with a tap still in progress or settled (no new button for them). */
    @Synchronized fun pending(): Set<String> =
        reqs.filter { !it.resolved && it.status !in UNRESOLVED }.map { it.receipt }.toSet()

    /** A tap in progress or settled for this row (no new button for it). A reused number's B is not blocked by A's bound tap. */
    @Synchronized fun pendingFor(receipt: String, txn: String): Boolean =
        reqs.any { !it.resolved && it.status !in UNRESOLVED && it.about(receipt, txn) }

    /** The newest tap for a receipt (and its Txn when known), for the line under it. */
    @Synchronized fun latest(receipt: String, txn: String = ""): Req? =
        reqs.filter { it.about(receipt, txn) }.maxByOrNull { it.at }?.copy()

    /** Taps a person must check, oldest first. */
    @Synchronized fun toCheck(now: Long = System.currentTimeMillis()): List<Req> =
        reqs.filter { needsCheck(it, now) }.map { it.copy() }

    /** A person checked it on the tablet. A sent tap keeps its id and is still asked about. */
    @Synchronized fun dismiss(id: String) { reqs.firstOrNull { it.id == id }?.resolved = true; save() }

    /** A repeat tap retries the same durable request; a failed save never creates a second id. */
    /** Only a tap with the same Txn is reused: an old unbound tap is never given the new row's Txn. */
    @Synchronized fun addOrReuse(receipt:String,txn:String=""):Boolean {
        val number=Lookup.digits(receipt)
        val prior=reqs.lastOrNull { it.receipt==number && it.txn==txn && !it.resolved && it.status !in UNRESOLVED }
        if(prior!=null) return prior.durable || save()
        reqs += Req(UUID.randomUUID().toString(), number, System.currentTimeMillis(), txn = txn, shown = Lookup.recorded(receipt))
        return save()
    }

    /** 114: Picked up taps that haven't reached a server yet (not sent, not settled, not set aside by a person). */
    @Synchronized fun waitingTaps(): Int = reqs.count { !it.sent && !it.resolved && it.status !in FINAL }

    /** Saves the taps; false = couldn't save (the warning is shown). */
    @Synchronized fun add(receipts: List<String>): Boolean {
        val now = System.currentTimeMillis()
        receipts.forEach { reqs += Req(UUID.randomUUID().toString(), Lookup.digits(it), now, shown = Lookup.recorded(it)) }
        return save()
    }

    /** Sends what isn't sent yet and asks for the outcome of the rest. Network; call off the main thread. */
    fun sync(shouldYield: () -> Boolean = { false }): Outcome {
        if (!configured()) return Outcome(emptyList(), emptyList(), emptyList(), false)
        fun read() = JSONObject(configFile.readText().trim())
        val cfg = if (databaseEnough()) runCatching { read() }.getOrNull() else read()   // 135
        val url = cfg?.getString("url").orEmpty(); val secret = cfg?.getString("secret").orEmpty()
        val sent = mutableListOf<Req>(); val confirmed = mutableListOf<Req>(); val problems = mutableListOf<Req>()
        fun out(denied: Boolean): Outcome { synchronized(this) { save() }; return Outcome(sent, confirmed, problems, denied) }
        val todo = synchronized(this) {
            problems += housekeep(reqs, System.currentTimeMillis(), late = reads?.pickupsByDatabase() == true)
            if (reqs.any { !it.durable }) save() // storage may have recovered: retry the save first
            // 126: a sent tap stuck as "db" with Google's QUEUED (only Google's request answers QUEUED) is Google's again
            reqs.filter { it.sent && (it.via == "db" || it.via == "db?") && it.status == "QUEUED" }.forEach { it.via = "google"; save() }
            // Only taps already saved with their id may leave the phone.
            reqs.filter { it.durable && it.status !in FINAL }.toList()
        }
        // 120 (finding 4): after the final word, a tap Google took before it (sent, via "google") is asked at the database too.
        val fin = reads?.finalHeard() == true
        for (r in todo.filter { !it.sent || (fin && it.via == "google") }) {
            if (shouldYield()) return out(false)
            if (byDatabase(r, confirmed, problems)) continue
            if (googleDown()) continue   // 113: Google unreachable a moment ago: this tap waits, the database's taps still go
            val res = google(url, JSONObject().put("secret", secret).put("mode", "pickupRequest").put("requestId", r.id)
                .put("receipt", r.receipt).put("revision", "").put("at", java.time.Instant.ofEpochMilli(r.at).toString())
                .also { if (r.txn.isNotEmpty()) it.put("txnId", r.txn) }) ?: continue
            val result = res.optString("result")
            if (result == "DENIED") return out(true)
            val next = afterRequest(result) ?: continue
            synchronized(this) {
                r.status = next
                com.tailoring24.diagnostics.OperationTrace.mark("sofia_pickup_state", r.id, if (next in setOf("QUEUED", "APPLIED", "REJECTED", "ALREADY_PICKED_UP", "UNVERIFIED", "HELD")) next else "unknown", 0)
                if (next == "QUEUED") { r.sent = true; r.sentAt = System.currentTimeMillis(); sent += r } else problems += r
            }
        }
        for (batch in batches(todo.filter { it.sent && it.via != "db" }.map { it.id })) {
            if (shouldYield()) return out(false)
            if (googleDown()) break
            val res = google(url, JSONObject().put("secret", secret).put("mode", "pickupStatus").put("requestIds", JSONArray(batch))) ?: break
            if (res.optString("result") == "DENIED") return out(true)
            val states = res.optJSONObject("states") ?: res.optJSONObject("statuses") ?: res
            synchronized(this) {
                for (r in todo.filter { it.id in batch }) {
                    val s = states.optString(r.id, "")
                    if (s.isEmpty() || s == r.status || s == "UNKNOWN") continue // keep asking, same id
                    r.status = s
                    com.tailoring24.diagnostics.OperationTrace.mark("sofia_pickup_state", r.id, if (s in setOf("QUEUED", "APPLIED", "REJECTED", "ALREADY_PICKED_UP", "UNVERIFIED", "HELD")) s else "unknown", 0)
                    when (s) { "APPLIED" -> confirmed += r; in UNRESOLVED, "ALREADY_PICKED_UP" -> problems += r }
                }
            }
        }
        return out(false)
    }

    /** 113: Google's web app, or null when it can't be reached (then it is skipped for a minute; nothing is lost, the tap stays here). */
    @Volatile private var googleDownUntil = 0L
    private fun googleDown() = clock() < googleDownUntil
    private fun google(url: String, body: JSONObject): JSONObject? = try { post(url, body) }
        catch (e: java.io.IOException) { googleDownUntil = clock() + Finishes.GOOGLE_DOWN_MS; null }

    /** 113: a Picked up tap bound to its order goes to the shop's database first (035). True = handled there (decided, or its answer
     *  was lost and it is asked there again); false = Pickups' web app, as before (no database, no order ID, or its switch is off). */
    private fun byDatabase(r: Req, confirmed: MutableList<Req>, problems: MutableList<Req>): Boolean {
        val d = reads ?: return false
        // 117 (gap 11): after the final word a tap never goes to Google: no order ID, no database answer or a refusal = it waits here
        val fin = d.finalHeard()
        // Before the final word, a tap handed to Google is asked there, never twice. 120 (finding 4, 8210573128): after it, Google
        // rests and would never answer: the database is asked with the same id (its op id). It has it = closed; it hasn't = saved
        // there once. Google's own queue keeps the same id, so the tap is never counted twice.
        if (r.via == "google" && !fin) return false
        if (r.txn.isEmpty()) return fin
        // 126 (found on the emulator): a tap Google already has keeps its mark while the database is asked about it. Marked "db" on a
        // lost answer, it was neither asked at the database again nor at Google for its state, and stayed "waiting" for good.
        val googleHas = r.sent && r.via == "google"
        if (r.via == "" || r.via == "google") { if (!d.on() || d.down()) return fin; if (!googleHas) synchronized(this) { r.via = "db?"; save() } }
        when (val t = d.pickupTap(r.id, r.txn, r.at)) {
            is Direct.Tap.Saved -> synchronized(this) {
                r.via = "db"; r.sent = true; if (r.sentAt == 0L) r.sentAt = System.currentTimeMillis()
                r.status = tapState(t.result)
                com.tailoring24.diagnostics.OperationTrace.mark("sofia_pickup_state", r.id, if (r.status in setOf("APPLIED", "ALREADY_PICKED_UP")) r.status else "unknown", 0)
                if (r.status in DONE) confirmed += r else problems += r
            }
            Direct.Tap.Lost -> synchronized(this) { r.via = if (googleHas) "google" else "db" }   // it may have it: never Google as well
            // 124 (PR #38 8211849519 / 8212248933): the database's own "google decides" = it doesn't take taps (before step 3, or after
            // its way back) and doesn't have this one (035 looks first). The tap goes to Pickups' web app as before 117, also after the
            // final word, and also when it was marked "db" (its answer was lost while step 3 was on). Otherwise nobody took it, and
            // after 24 h it was never sent. A tap Google already has stays Google's: asked there for its state, never sent twice.
            Direct.Tap.GoogleDecides -> { synchronized(this) { r.via = "google"; save() }; return r.sent }
            // Any other "not saved" (no approval, not a tap, no database): as in 120. After the final word it waits here (117).
            Direct.Tap.NotSaved -> { if (googleHas) return true
                synchronized(this) { r.via = if (r.via == "db") "db" else if (fin) "" else "google" }; return r.via == "db" || fin }
        }
        return true
    }

    // Apps Script answers a POST with a redirect to the result, which must be fetched with GET.
    private fun post(url: String, body: JSONObject): JSONObject =
        if (reads?.pickupsRestGoogle() == true) throw GoogleRests()   // 119: not one request to Pickups' web app while Google rests
        else if (url.isEmpty()) throw java.io.IOException("No Pickups web app on this device")   // 135: the tap waits here
        else SofiaTrace.post("sofia_pickup_server", body) { postObserved(url, body) }

    private fun postObserved(url: String, body: JSONObject): JSONObject {
        poster?.let { return it(url, body) }
        var c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = TIMEOUT_MS; c.readTimeout = TIMEOUT_MS
        c.instanceFollowRedirects = false
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        var code = c.responseCode
        var hops = 0
        while (code in 300..399 && hops++ < 5) {
            val next = c.getHeaderField("Location") ?: break
            c = URL(next).openConnection() as HttpURLConnection
            c.connectTimeout = TIMEOUT_MS; c.readTimeout = TIMEOUT_MS
            code = c.responseCode
        }
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) throw Exception("HTTP $code")
        return JSONObject(text)
    }

    private fun load() {
        // A leftover .tmp is an interrupted write: the last good file is the real one.
        if (!queueFile.isFile) return
        try {
            val a = JSONArray(queueFile.readText())
            for (i in 0 until a.length()) a.getJSONObject(i).run {
                // Older files lack "resolved"/"sentAt": read as not checked / unknown, nothing pending is lost.
                reqs += Req(getString("id"), getString("receipt"), getLong("at"), optBoolean("sent"), optString("status"),
                    optBoolean("resolved"), optLong("sentAt", if (optBoolean("sent")) getLong("at") else 0L), durable = true, txn = optString("txn"), shown = optString("shown"), via = optString("via"))
            }
        } catch (e: Exception) {
            reqs.clear()
            recoveryFlag.writeText("unreadable queue at ${System.currentTimeMillis()}")
            val aside = File(dir, "pickup-queue.unreadable-${System.currentTimeMillis()}.json")
            if (!replace(queueFile, aside)) queueBlocked = true
        }
    }

    /** Write then swap in; on any failure the last good file stays and the warning shows. */
    private fun save(): Boolean {
        if (queueBlocked) { saveFailed = true; return false }
        val a = JSONArray()
        reqs.forEach { a.put(JSONObject().put("id", it.id).put("receipt", it.receipt).put("at", it.at).put("sent", it.sent)
            .put("status", it.status).put("resolved", it.resolved).put("sentAt", it.sentAt).put("txn", it.txn).put("shown", it.shown).put("via", it.via)) }
        val ok = try {
            FileOutputStream(tmpFile).use { it.write(a.toString().toByteArray()); it.fd.sync() }
            replace(tmpFile, queueFile)
        } catch (e: Exception) { false }
        saveFailed = !ok
        if (!ok) com.tailoring24.diagnostics.OperationTrace.mark("sofia_pickup_local_save", "", "failed", 0)
        if (ok) reqs.forEach { it.durable = true }
        return ok
    }
}
