package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

// "Picked up" requests to the Pickups web app (format agreed with Pickups — Mac, Pickups-Builder PR #2).
// The phone never writes to the sheet itself: it posts one request per tap with its own phone-only key.
//
// Direct MASTER write (Pickups-Builder #8, server contract in Pickups-Builder PR #9): a tap with the row's Txn goes as
// `pickupCommit {opId, txn, action:"pickup"}` (opId = the tap's request id, the same on every resend). The server records
// it through the Samsung tablets' guarded path and writes MASTER at once; it answers COMMITTED only after MASTER reads back,
// PENDING when it is recorded and the server itself retries MASTER (no tablet or Daily Report needed), BUSY when nothing was
// recorded (resend the same opId). PENDING is never a pickup on this screen: the server owns the write from there, and the
// phone only asks pickupStatus (the same id; QUEUED until MASTER reads back, then APPLIED) until it is settled.
// One route per tap (Sofia review 6905939137): DENIED never moves a tap to pickupRequest, since it can't tell an older server
// from a refused key, and an id sent one way is never sent the other. This client is released only after the server.
// A tap without a Txn, and a tap already sent the old way before this update, still use `pickupRequest`, which only the
// tablet applies (exactly one active order): never the server, never by number alone.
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
) {
    // durable = this exact record (with its id) is in the queue file; not stored, true for everything read back.
    // txn = the Txn of the row the person tapped (Pickups 25a539c), fixed when the tap is made and sent on every retry;
    // "" for a tap made without one (column absent, or saved by 0.56): never given one later.
    data class Req(val id: String, val receipt: String, val at: Long, var sent: Boolean = false, var status: String = "",
                   var resolved: Boolean = false, var sentAt: Long = 0L, var durable: Boolean = false, val txn: String = "",
                   val shown: String = "", // shown = the recorded spelling when it differs; only the plain number is sent
                   var route: String = "", // COMMIT = answered by pickupCommit; LEGACY = sent as pickupRequest; "" = not yet
                   var orderSeq: Long = -1L) { // the server's order record seq in the commit answer (-1 = none): kept for the view watermark
        fun number() = shown.ifEmpty { receipt }
        /**
         * This tap is about that row: same number, and the same Txn whenever both are known (number only otherwise).
         * A tap answered by pickupCommit is about its exact Txn only (Codex 6911309720): a stale READY row of the same order
         * is covered by it while the published list catches up, but never a row with another or no Txn.
         */
        fun about(receipt: String, txn: String) = this.receipt == Lookup.digits(receipt) &&
            if (route == COMMIT) this.txn == txn else (this.txn.isEmpty() || txn.isEmpty() || this.txn == txn)
    }

    /** What one sync found, for short messages: newly sent, confirmed by the tablet, needing a person, key refused. */
    data class Outcome(val sent: List<Req>, val confirmed: List<Req>, val problems: List<Req>, val denied: Boolean)

    companion object {
        // Final answers (Pickups API 5c50055) plus the phone's own NEEDS_CHECK.
        val DONE = setOf("APPLIED", "ALREADY_PICKED_UP")                                          // settled by the tablet
        val UNRESOLVED = setOf("NOT_FOUND", "AMBIGUOUS", "EXPIRED", "BAD_REQUEST", "NEEDS_CHECK",  // a person must check
            "NOT_READY", "NOT_IN_MASTER", "NEEDS_REVIEW", "FULL")                                  // pickupCommit's own
        const val COMMIT = "commit"
        const val LEGACY = "legacy"
        const val PENDING = "PENDING" // recorded on the server, MASTER not read back yet: not a pickup on screen
        val FINAL = DONE + UNRESOLVED
        const val DAY_MS = 24 * 3600_000L
        const val NO_ANSWER_MS = 30 * 60_000L // the tablet applies within ~15 min
        const val STATUS_BATCH = 20           // ids per pickupStatus call (the server caps open requests at 20)
        private const val TIMEOUT_MS = 10_000

        /** pickupRequest reply -> new status for the request, or null to keep it unsent and retry (FULL, network). */
        fun afterRequest(result: String): String? = when (result) {
            "QUEUED", "ALREADY" -> "QUEUED"
            "BAD_REQUEST" -> "BAD_REQUEST"
            else -> null // FULL / DENIED / anything new: keep, try again later
        }

        /**
         * pickupCommit reply -> new status, or null to keep the tap and resend the same opId (BUSY, FULL, FAILED, anything new).
         * ALREADY is the server's word that this order is picked up and in MASTER (Codex 6905341864: otherwise it says PENDING).
         */
        fun afterCommit(result: String, retry: Boolean = false): String? = when {
            retry -> null // BUSY, or FULL with retry: nothing was saved; the same opId later
            result == "COMMITTED" -> "APPLIED"
            result == "ALREADY" -> "ALREADY_PICKED_UP"
            result == PENDING -> PENDING
            result in setOf("NOT_READY", "NOT_IN_MASTER", "NEEDS_REVIEW", "EXPIRED", "BAD_REQUEST", "FULL") -> result // final
            else -> null
        }

        /**
         * Once a minute: a tap that never reached the server within 24 h becomes NEEDS_CHECK (never sent late,
         * never dropped); only settled or person-checked records older than 24 h are removed. Returns the new NEEDS_CHECKs.
         */
        fun housekeep(reqs: MutableList<Req>, now: Long): List<Req> {
            val flagged = reqs.filter { !it.sent && it.status !in FINAL && now - it.at > DAY_MS }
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
            r.route == COMMIT && r.status == "APPLIED" -> "Picked up — saved in MASTER"
            r.route == COMMIT && r.status == "ALREADY_PICKED_UP" -> "Already picked up — in MASTER"
            r.status == "APPLIED" -> "Picked up — confirmed by the tablet"
            r.status == "ALREADY_PICKED_UP" -> "Already picked up on the tablet"
            !r.durable -> "Picked up NOT saved on the phone — mark it on the tablet"
            r.resolved -> "Picked up — checked on the tablet by staff"
            r.status in UNRESOLVED -> "Picked up NOT confirmed — check on the tablet"
            r.route == COMMIT && r.sent -> "Picked up — recorded, saving to MASTER"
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
            "NOT_READY" -> "#$receipt: not on the ready list — look it up again"
            "NOT_IN_MASTER" -> "#$receipt: MASTER has no single row for this order — check MASTER"
            "NEEDS_REVIEW" -> "#$receipt: recorded, but MASTER doesn't show the pickup — check MASTER"
            "FULL" -> "#$receipt: the order record is full — mark it on the tablet"
            PENDING -> "#$receipt: recorded, MASTER not confirmed yet — check MASTER"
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

    fun configured() = configFile.isFile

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
    /** The newest tap for a receipt number, whatever its Txn: for counts only, never for a row's state. */
    @Synchronized fun newest(receipt: String): Req? = reqs.filter { it.receipt == Lookup.digits(receipt) }.maxByOrNull { it.at }?.copy()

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

    /** Saves the taps; false = couldn't save (the warning is shown). */
    @Synchronized fun add(receipts: List<String>): Boolean {
        val now = System.currentTimeMillis()
        receipts.forEach { reqs += Req(UUID.randomUUID().toString(), Lookup.digits(it), now, shown = Lookup.recorded(it)) }
        return save()
    }

    /** Sends what isn't sent yet and asks for the outcome of the rest. Network; call off the main thread. */
    fun sync(): Outcome {
        if (!configured()) return Outcome(emptyList(), emptyList(), emptyList(), false)
        val cfg = JSONObject(configFile.readText().trim())
        val url = cfg.getString("url"); val secret = cfg.getString("secret")
        val sent = mutableListOf<Req>(); val confirmed = mutableListOf<Req>(); val problems = mutableListOf<Req>()
        fun out(denied: Boolean): Outcome { synchronized(this) { save() }; return Outcome(sent, confirmed, problems, denied) }
        val todo = synchronized(this) {
            problems += housekeep(reqs, System.currentTimeMillis())
            if (reqs.any { !it.durable }) save() // storage may have recovered: retry the save first
            // Only taps already saved with their id may leave the phone.
            reqs.filter { it.durable && it.status !in FINAL }.toList()
        }
        for (r in todo.filter { !it.sent }) {
            if (commits(r)) {
                if (commitOne(url, secret, r) == "DENIED") return out(true) // kept unsent, same opId, same route next time
                synchronized(this) { when (r.status) { "APPLIED", "ALREADY_PICKED_UP" -> confirmed += r; in UNRESOLVED -> problems += r } }
                continue
            }
            val res = post(url, JSONObject().put("secret", secret).put("mode", "pickupRequest").put("requestId", r.id)
                .put("receipt", r.receipt).put("revision", "").put("at", java.time.Instant.ofEpochMilli(r.at).toString())
                .also { if (r.txn.isNotEmpty()) it.put("txnId", r.txn) })
            val result = res.optString("result")
            if (result == "DENIED") return out(true)
            val next = afterRequest(result) ?: continue
            synchronized(this) {
                r.status = next
                if (next == "QUEUED") { r.sent = true; r.sentAt = System.currentTimeMillis(); r.route = LEGACY; sent += r } else problems += r
            }
        }
        for (batch in batches(todo.filter { it.sent && it.status !in FINAL }.map { it.id })) { // after PENDING too: a small read, the server retries
            val res = post(url, JSONObject().put("secret", secret).put("mode", "pickupStatus").put("requestIds", JSONArray(batch)))
            if (res.optString("result") == "DENIED") return out(true)
            val states = res.optJSONObject("states") ?: res.optJSONObject("statuses") ?: res
            synchronized(this) {
                for (r in todo.filter { it.id in batch }) {
                    val s = states.optString(r.id, "")
                    if (s.isEmpty() || s == r.status || s == "UNKNOWN") continue // keep asking, same id
                    if (r.route == COMMIT && s == "QUEUED") continue          // recorded, MASTER not read back: still PENDING
                    r.status = s
                    when (s) {
                        "APPLIED" -> confirmed += r
                        "ALREADY_PICKED_UP" -> if (r.route == COMMIT) confirmed += r else problems += r // a commit: read back in MASTER
                        in UNRESOLVED -> problems += r
                    }
                }
            }
        }
        return out(false)
    }

    /**
     * The server's order record (OrderView), or null: not configured, no network, an older server (DENIED to this key),
     * or a reply that doesn't check out. Read-only and small (UNCHANGED carries no picks). Network; off the main thread.
     */
    fun snapshot(prior: OrderView.View?): OrderView.Read = try {
        if (!configured()) OrderView.Read.Unsupported else {
            val cfg = JSONObject(configFile.readText().trim())
            val reply = post(cfg.getString("url"), OrderView.request(cfg.getString("secret"), prior))
            if (reply.optString("result") == "DENIED") OrderView.Read.Unsupported // v38, or a refused key: see OrderView.Tracker
            else OrderView.parse(reply, prior)?.let { OrderView.Read.Answer(it) } ?: OrderView.Read.Failed // BUSY, FAILED, bad reply
        }
    } catch (e: Exception) { OrderView.Read.Failed }

    /** A tap that goes by pickupCommit: it has the row's Txn and was never sent the old way (only unsent taps are committed). */
    private fun commits(r: Req) = r.txn.isNotEmpty() && r.route != LEGACY

    /** One pickupCommit for [r] with its own id as opId; returns the server's result (the status is kept on [r]). */
    private fun commitOne(url: String, secret: String, r: Req): String {
        val res = post(url, JSONObject().put("secret", secret).put("mode", "pickupCommit").put("opId", r.id)
            .put("txn", r.txn).put("action", "pickup"))
        val result = res.optString("result")
        val seq = res.optLong("orderSeq", -1L)
        val next = afterCommit(result, res.optBoolean("retry")) ?: return result // BUSY / FULL / DENIED / new: nothing changes, same opId next time
        synchronized(this) {
            if (r.status in FINAL) return result // a later answer already settled it (a sync and a tap asked at once)
            r.status = next; r.route = COMMIT; if (seq >= 0) r.orderSeq = seq
            if (!r.sent) { r.sent = true; r.sentAt = System.currentTimeMillis() }
            save()
        }
        return result
    }

    /**
     * Right after a tap: one pickupCommit for that tap, so a normal pickup reaches MASTER while the person waits.
     * Returns the tap as it now stands; a network failure, a busy server or an older server leaves it for [sync]
     * (same opId). Network; call off the main thread.
     */
    fun commitNow(id: String): Req? {
        if (!configured()) return null
        val r = synchronized(this) { reqs.firstOrNull { it.id == id && it.durable && it.status !in FINAL } } ?: return latestById(id)
        if (commits(r)) runCatching {
            val cfg = JSONObject(configFile.readText().trim())
            commitOne(cfg.getString("url"), cfg.getString("secret"), r)
        }
        return latestById(id)
    }

    @Synchronized private fun latestById(id: String): Req? = reqs.firstOrNull { it.id == id }?.copy()

    // Apps Script answers a POST with a redirect to the result, which must be fetched with GET.
    private fun post(url: String, body: JSONObject): JSONObject =
        SofiaTrace.post("sofia_pickup_server", body) { postObserved(url, body) }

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
                    optBoolean("resolved"), optLong("sentAt", if (optBoolean("sent")) getLong("at") else 0L), durable = true, txn = optString("txn"), shown = optString("shown"),
                    // Before the direct write every sent tap was a pickupRequest: it keeps being asked about that way.
                    route = optString("route", if (optBoolean("sent")) LEGACY else ""), orderSeq = optLong("orderSeq", -1L))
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
            .put("status", it.status).put("resolved", it.resolved).put("sentAt", it.sentAt).put("txn", it.txn).put("shown", it.shown).put("route", it.route).put("orderSeq", it.orderSeq)) }
        val ok = try {
            FileOutputStream(tmpFile).use { it.write(a.toString().toByteArray()); it.fd.sync() }
            replace(tmpFile, queueFile)
        } catch (e: Exception) { false }
        saveFailed = !ok
        if (ok) reqs.forEach { it.durable = true }
        return ok
    }
}
