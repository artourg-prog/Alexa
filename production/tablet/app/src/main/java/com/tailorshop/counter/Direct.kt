package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// The shop's new database (Supabase), read only, for what Sofia asked Google for that it can already answer:
//   - which live receipt a number means, before a finish scan is saved (shop_ready_contact; was Reader findReceipt);
//   - the Approved Workers names (shop_directory; was the list in finish-config.json);
//   - the order lists for Find, a reopened row and Picked up (shop_sofia_orders; was the three Sheets tabs), 109;
//   - which saved reports hold a receipt (shop_report_state; was Reader receiptReportStatus), 109.
// Google stays the fallback: when the database is off, not approved yet, or doesn't answer, Sofia does exactly what it did
// before. Nothing here writes a receipt, a scan or a text.
//
// The address, public key and this tablet's pass are 106's (DirectScan): one device, one approval. Off in a build without the address.
class Direct(
    private val dir: File,
    private val wire: ((String, JSONObject) -> String)? = null, // null = off
    private val pass: () -> String? = { null },                 // the approved pass, or null while waiting / off
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val DIRECTORY_EVERY_MS = 10 * 60_000L
        const val DOWN_MS = 60_000L             // after a failed call, go straight to Google for a minute
        const val TIMEOUT_MS = 3_000
        const val FINAL_FILE = "final-word.txt"
        const val RESTS_FILE = "google-rests.txt"
        /** 119 (database 106): Google rests on this device: MASTER's pause, as last heard on an order-list read. File only; any thread. */
        fun pauseHeard(dir: File): Boolean = File(dir, RESTS_FILE).let { it.isFile && it.readText().trim() == "true" }
        /** 122 (Google list line 5, PR #38 8211547075 / 8211552493): Google also rests after the final word, so Sofia asks the database
         *  or shows its saved list, never Google (sign-in, Sheets, Reader findReceipt / receiptReportStatus, Pickups' web app, Drive),
         *  also when the database is slow or doesn't answer. Before the final word only MASTER's pause rests it, as in 119. */
        fun googleRests(dir: File): Boolean = pauseHeard(dir) || finalHeard(dir)
        const val PICKUPS_FILE = "pickups-database.txt"
        /** 124: the database took a Picked up tap itself (step 3 on), as last heard; "google decides" turns it back. File only. */
        fun pickupsByDatabase(dir: File): Boolean = File(dir, PICKUPS_FILE).let { it.isFile && it.readText().trim() == "true" }
        /** 124 (PR #38 8211930629): Pickups' web app rests under MASTER's pause, or after the final word once the database decides
         *  pickups. Until then a tap the database leaves to Google goes there (123), also after the final word. */
        fun pickupsRestGoogle(dir: File): Boolean = pauseHeard(dir) || finalHeard(dir) && pickupsByDatabase(dir)
        /** 120: the final word, as last heard on an order-list read. File only; any thread (SwitchDay). */
        fun finalHeard(dir: File): Boolean = File(dir, FINAL_FILE).let { it.isFile && it.readText().trim() == "true" }
        const val HELD_NOTED_FILE = "past-day-held-noted.txt"   // 132
        const val STATE_EVERY_MS = 120_000L     // "still here" with the same count, as Receipts' DirectNotes            // a finish save never waits long for the database before the Reader

        /** shop_ready_contact reply → the txId to bind. Only exactly one live, not voided receipt binds; 2+ (or only voided
         *  rows) leave it unbound, the same rule as [Finishes.resolution]. Null = ask the Reader: no answer, or no row at all. */
        fun resolution(reply: JSONObject): Finishes.Resolution? {
            if (!reply.optBoolean("ok", false)) return null
            val a = reply.optJSONArray("receipts") ?: return null
            // No row at all: MASTER may still hold it (paper / photo receipts, October rows), so the Reader decides (review 8177486688).
            // Only voided rows: stays unbound, as before.
            if (a.length() == 0) return null
            val live = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { !it.optBoolean("voided", false) }
            val tx = if (live.size == 1) live[0].optString("tx_id").trim() else ""
            return Finishes.Resolution(true, tx)
        }

        /** shop_directory reply → worker names, or null when the database has no whole list ("half a list never replaces"). */
        fun workers(reply: JSONObject): List<String>? {
            if (!reply.optBoolean("ok", false)) return null
            val w = reply.optJSONArray("workers") ?: return null
            val names = (0 until w.length()).map { w.optString(it).trim() }.filter { it.isNotEmpty() }.distinct()
            return names.ifEmpty { null }
        }

        private val SHOP = ZoneId.of("America/Los_Angeles")
        private val MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        private fun shopTime(ms: Long, dayOnly: Boolean = false) = Instant.ofEpochMilli(ms).atZone(SHOP).format(if (dayOnly) DAY else MINUTE)
        private fun dollars(cents: Long) = "$" + (cents / 100) + "." + (cents % 100).toString().padStart(2, '0')

        val ORDER_HEADER = listOf("Receipt #", "Customer", "Phone", "Date", "M.T.", "Payment Type", "Total", "Account", "Description", "Txn")
        val INDEX_HEADER = listOf("Receipt #", "Phone", "Customer", "Status", "Promised", "Collected At", "Updated At")

        /**
         * shop_sofia_orders reply → the same three tabs Sofia read from Google, so Find, the copy on the device and the list's
         * age work unchanged. All Receipts = not picked up (NOT_READY / READY); Order Index = those plus picked up in the last
         * 14 days; Sync Status = the database's own "as of" (when it last copied MASTER). A deleted order is on neither, as when
         * Google drops it. The phone is only its last 4 digits. Null when the database has no whole list.
         */
        fun lists(reply: JSONObject, orders: JSONArray): Sheets.Lists? {
            if (!reply.optBoolean("ok", false)) return null
            val asOf = reply.optLong("as_of", 0L).takeIf { it > 0 } ?: return null
            val updated = shopTime(asOf)
            val all = mutableListOf(ORDER_HEADER); val index = mutableListOf(INDEX_HEADER)
            for (k in 0 until orders.length()) {
                val o = orders.optJSONObject(k) ?: continue
                val state = o.optString("state"); val number = o.optString("number").trim()
                if (number.isEmpty() || state !in setOf("NOT_READY", "READY", "COLLECTED")) continue
                fun t(f: String) = if (o.isNull(f)) "" else o.optString(f).trim()
                // 115 (086): every number's last 4 ("0102 0101"), today's first; Lookup.last4s reads it. Only phone_last4 without 086.
                val all4 = o.optJSONArray("phone_last4s")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.matches(Regex("[0-9]{4}")) } }.orEmpty()
                val phone = if (all4.size >= 2) all4.joinToString(" ") else t("phone_last4")
                val cents = if (o.isNull("total_cents")) -1L else o.optLong("total_cents", -1L)
                if (state != "COLLECTED") all += listOf(number, t("customer"), phone, t("date"), t("tailor"), t("payment"),
                    if (cents >= 0) dollars(cents) else "", t("account"), t("work"), t("tx_id"))
                val collected = if (o.isNull("collected_at")) 0L else o.optLong("collected_at", 0L)
                index += listOf(number, phone, t("customer"), state, t("promised"),
                    if (collected > 0) shopTime(collected, o.optBoolean("day_only", false)) else "", updated)
            }
            val sync = listOf(listOf("last_success_at", Instant.ofEpochMilli(asOf).atZone(SHOP).toOffsetDateTime().toString()), listOf("sync_state", "CONNECTED"))
            return Sheets.Lists(all, index, null, sync)
        }

        /** shop_report_state reply → the Reader's receiptReportStatus answer (records of date / worker / receiptId / savedAt),
         *  or null when the database can't say. No record at all is also null: October's reports (and any day the copier
         *  missed) aren't in the database, so its "not in a saved report" may be wrong; the Reader decides (review 8178241042). */
        fun reportState(reply: JSONObject): JSONObject? {
            if (!reply.optBoolean("ok", false) || (reply.optJSONArray("records")?.length() ?: 0) == 0) return null
            return JSONObject(reply.toString()).put("source", "savedReports").put("truncated", reply.getJSONArray("records").length() >= 100)
        }
    }

    private val workersFile = File(dir, "direct-workers.json")
    @Volatile private var directoryAfter = 0L
    @Volatile private var downUntil = 0L

    /** True while the last call failed less than a minute ago: callers go straight to Google. */
    fun down(): Boolean = now() < downUntil

    fun on(): Boolean = wire != null

    /** The live receipts behind a number, or null when the database can't say (off, waiting, unreachable, refused). */
    fun resolve(number: String): Finishes.Resolution? = if (down()) null else try {
        (if (on()) pass() else null)?.let { p -> resolution(JSONObject(call("shop_ready_contact", JSONObject().put("p_token", p).put("p_number", Lookup.digits(number))))) }
    } catch (_: Exception) { downUntil = now() + DOWN_MS; null }

    /** Last whole workers list the database gave, kept across restarts; empty when it never gave one. */
    fun cachedWorkers(): List<String> = try {
        val a = JSONObject(workersFile.readText()).getJSONArray("workers")
        (0 until a.length()).map { a.getString(it) }
    } catch (_: Exception) { emptyList() }

    /** Asks the database for the workers list at most every 10 minutes; keeps it only when whole. Blocking: off main. */
    fun refreshDirectory() = synchronized(directoryLock) { refreshDirectoryLocked() }
    private val directoryLock = Any()   // 135: a screen that needs the first list waits for a read already on its way
    private fun refreshDirectoryLocked() {
        if (now() < directoryAfter && cachedWorkers().isNotEmpty() || down()) return   // 135: with no list at all, ask whenever a screen needs it
        try {
            if (!on()) return
            val p = pass() ?: return
            directoryAfter = now() + DIRECTORY_EVERY_MS
            val names = workers(JSONObject(call("shop_directory", JSONObject().put("p_token", p)))) ?: return
            val tmp = File(dir, "direct-workers.tmp")
            tmp.writeText(JSONObject().put("workers", JSONArray(names)).put("savedMs", now()).toString())
            if (!tmp.renameTo(workersFile)) tmp.delete()
        } catch (_: Exception) { downUntil = now() + DOWN_MS }
    }

    @Volatile private var snap: String? = null
    @Volatile private var lastOrders: JSONArray? = null

    /**
     * 117 (096; PR #38 gaps 4 and 11): the database's final word as last heard on an order-list read, kept on this device. Once true,
     * Sofia sends nothing new to Google: no addScan, no ready text or Picked up there, no Reader report check; it waits for the database.
     * Only a list answer that says "final": false turns it back (the shop undid the switch). Without 096 the answer says nothing: kept.
     */
    fun finalHeard(): Boolean = finalHeard(dir)
    /**
     * 119 (106; PR #38 8207402394): MASTER's pause as last heard, kept like the final word. While true Sofia asks Google for nothing:
     * no sheet read, no Reader, no Pickups web app, no Drive. Only a list answer saying "paused": false turns it back.
     */
    fun googleRests(): Boolean = googleRests(dir)
    fun pickupsByDatabase(): Boolean = pickupsByDatabase(dir)
    fun pickupsRestGoogle(): Boolean = pickupsRestGoogle(dir)
    private fun heard(r: JSONObject) {
        if (!r.optBoolean("ok", false)) return
        if (r.has("final") && !r.isNull("final")) keep(FINAL_FILE, r.optBoolean("final", false), finalHeard())
        if (r.has("paused") && !r.isNull("paused")) keep(RESTS_FILE, r.optBoolean("paused", false), pauseHeard(dir))
    }
    private fun keep(name: String, v: Boolean, was: Boolean) {
        if (v != was) File(dir, name).let { f -> File(dir, "$name.tmp").apply { writeText(v.toString()); renameTo(f) } }
    }

    /** The order lists from the database, or null when it can't give a whole list (then Google is read). Blocking: off main. */
    fun orders(): Sheets.Lists? = if (down() || !on()) null else try {
        pass()?.let { p ->
            val r = JSONObject(call("shop_sofia_orders", JSONObject().put("p_token", p).also { b -> snap?.let { b.put("p_if_snap", it) } }))
            heard(r)
            val rows = if (r.optBoolean("unchanged", false)) lastOrders else r.optJSONArray("orders")
            rows?.let { lists(r, it) }?.also { if (!r.optBoolean("unchanged", false)) { lastOrders = rows; snap = r.optString("snap").ifEmpty { null } } }
        }
    } catch (_: Exception) { downUntil = now() + DOWN_MS; null }

    /**
     * 115 (086): shop_sofia_find {last4} = only the open orders those 4 digits find, a few hundred bytes instead of the whole list, in the same shape
     * as orders(). Null when the database can't answer within Direct's 3 s (TIMEOUT_MS): then Sofia searches its own copy, as before. A failure here
     * never marks the database down, so the whole-list read is not affected. Blocking: off main.
     */
    fun find(last4: String): Sheets.Lists? = if (!last4.matches(Regex("[0-9]{4}")) || down() || !on()) null else try {
        pass()?.let { p ->
            val r = JSONObject(call("shop_sofia_find", JSONObject().put("p_token", p).put("p_body", JSONObject().put("last4", last4))))
            if (r.optString("last4") != last4) null else r.optJSONArray("orders")?.let { lists(r, it) }
        }
    } catch (_: Exception) { null }

    /**
     * The rehearsal without Google (8178888694): the database's word on a new finish (019). "final" = its yes is enough, as Google's
     * would be; "saved" = stored, Google decides; "already" = it has this scan from before; "kept:<why>" (118) = safe there until its receipt
     * or worker arrives, then put on the worker's day by the database itself; "no:<why>" = not taken; "" = nothing (off, not approved, no answer).
     */
    fun putScan(i: Finishes.Item, google: String = ""): String {
        if (!on() || down()) return ""
        val p = try { pass() } catch (_: Exception) { null } ?: return ""
        return try {
            val body = JSONObject().put("scanId", i.scanId).put("worker", i.worker).put("receipt", i.receipt).put("txId", i.expectedTx)
                .put("scannedAt", i.scannedAt).put("source", "sofia").also { if (google.isNotEmpty()) it.put("google", google) }
            // 135 (118): this Sofia understands "kept". readyId = this finish's own ready-text request, so whoever asks for the text, it is one.
            if (finalHeard()) { body.put("keeps", true); if (i.sendSms && i.smsId.isNotEmpty()) body.put("readyId", i.smsId) }
            val r = JSONObject(call("shop_put_scan", JSONObject().put("p_token", p).put("p_scan", body)))
            when {
                !r.optBoolean("ok", false) -> ""
                r.optString("result") == "saved" && r.optBoolean("final", false) -> "final"
                r.optString("result") == "already" && r.optBoolean("refused", false) -> "no:refused"
                r.optString("result") == "already" && r.has("confirmed") -> if (r.optBoolean("confirmed")) "final" else "saved"
                r.optString("result") in setOf("saved", "already") -> r.optString("result")
                r.optString("result") == "kept" -> "kept:" + r.optString("why").ifEmpty { "receipt" }
                // 130 (Active Orders Mac 8213990993): the database won't take it on its day ("not today": made before midnight, sent
                // after). Before the final word Google decides as before; after it, Finishes holds it for the owner with its own day.
                // 135: every other "no" with its reason too, so it is shown instead of "sending" for ever.
                r.optString("result") == "google" && r.optString("why").isNotEmpty() -> "no:" + r.optString("why")
                else -> ""
            }
        } catch (_: Exception) { downUntil = now() + DOWN_MS; "" }
    }

    /**
     * 124 (PR #38 8212450657): a finish Google said yes to, asked again after the final word with that yes (shop_put_scan, 108).
     * "yes" = the database has it confirmed: saved with its final word, or "already" (sent with Google's yes, the stored row is
     * confirmed in the same call). "no:<why>" = it won't take this scan, for good (not today, worker, receipt, voided...). "" = no
     * answer: asked again later.
     */
    fun reAsk(i: Finishes.Item): String {
        if (!on() || down()) return ""
        val p = try { pass() } catch (_: Exception) { null } ?: return ""
        return try {
            val body = JSONObject().put("scanId", i.scanId).put("worker", i.worker).put("receipt", i.receipt).put("txId", i.expectedTx)
                .put("scannedAt", i.scannedAt).put("source", "sofia").put("google", "yes")
            val r = JSONObject(call("shop_put_scan", JSONObject().put("p_token", p).put("p_scan", body)))
            when {
                !r.optBoolean("ok", false) -> ""
                r.optString("result") == "saved" && r.optBoolean("final", false) -> "yes"
                // 108's "already" doesn't say whether the stored row was refused (8212549903): a refused or unconfirmed one is
                // never shown as added once the database says so in this answer ("refused": true / "confirmed": false)
                r.optString("result") == "already" && r.optBoolean("refused", false) -> "no:refused"
                r.optString("result") == "already" && r.has("confirmed") && !r.optBoolean("confirmed") -> ""
                r.optString("result") == "already" -> "yes"
                r.optString("result") == "google" -> "no:" + r.optString("why").ifEmpty { "google" }
                else -> ""
            }
        } catch (_: Exception) { downUntil = now() + DOWN_MS; "" }
    }

    /** 035 (Pickups Mac's proposal, PR #38 8178743896): a Picked up tap decided by the database. Same three outcomes as [readyText]. */
    sealed class Tap {
        data class Saved(val result: String, val mark: JSONObject?) : Tap()
        object NotSaved : Tap()
        /** 124 (PR #38 8212248933, Active Orders Mac's cure): the database's own "google decides". 035 looks for the stored tap first,
         *  so this proves the database doesn't have it: a tap marked "db" may go to Google on this answer, and only on this one. */
        object GoogleDecides : Tap()
        object Lost : Tap()
    }
    private val TAP_NOTHING_SAVED = setOf("unknown device", "waiting for approval", "not a tap", "google decides")

    /** shop_pickup_tap {opId, txId, action: pickup, tapAt}. Only for a tap bound to its order's ID: never a receipt number. */
    fun pickupTap(opId: String, txId: String, tapAt: Long): Tap {
        if (!on() || txId.isEmpty()) return Tap.NotSaved
        val p = try { pass() } catch (_: Exception) { null } ?: return Tap.NotSaved
        val raw = try {
            call("shop_pickup_tap", JSONObject().put("p_token", p).put("p_tap", JSONObject().put("opId", opId).put("txId", txId).put("action", "pickup").put("tapAt", tapAt)))
        } catch (e: Exception) {
            downUntil = now() + DOWN_MS
            return if (e.message == "HTTP 404") Tap.NotSaved else Tap.Lost
        }
        val r = try { JSONObject(raw) } catch (_: Exception) { return Tap.Lost }
        if (!r.optBoolean("ok", false)) return when (r.optString("error")) {
            "google decides" -> { keep(PICKUPS_FILE, false, pickupsByDatabase()); Tap.GoogleDecides }
            in TAP_NOTHING_SAVED -> Tap.NotSaved
            "operation already used" -> Tap.Saved("BAD_REQUEST", null)   // our id names another tap: nothing saved, a person checks
            else -> Tap.Lost
        }
        if (r.optString("opId") != opId) return Tap.Lost
        keep(PICKUPS_FILE, true, pickupsByDatabase())   // 124: the database decides pickups now
        return Tap.Saved(r.optString("result").trim().uppercase(), r.optJSONObject("mark"))
    }

    /** 111: what became of a ready-text request: saved with a state, certainly not saved, or not known (the answer was lost). */
    private val NOTHING_SAVED = setOf("unknown device", "waiting for approval", "not a request")

    sealed class Text {
        data class Saved(val state: String, val reason: String) : Text()
        object NotSaved : Text()
        object Lost : Text()
    }

    /** Asks the database for the ready text (shop_ready_request; the same id again returns its current state, never a second
     *  text). 404 (no function), not approved or `ok: false` = [Text.NotSaved]; any other failure = [Text.Lost]. */
    fun readyText(requestId: String, txId: String, receipt: String, by: String, scanId: String): Text {
        if (!on()) return Text.NotSaved
        val p = try { pass() } catch (_: Exception) { null } ?: return Text.NotSaved
        val raw = try {
            call("shop_ready_request", JSONObject().put("p_token", p).put("p_request", JSONObject().put("requestId", requestId)
                .apply { if (txId.matches(Regex("r-[0-9a-f]{32}"))) put("txId", txId) }.put("receipt", receipt).put("by", by).put("source", "sofia").put("scanId", scanId)))
        } catch (e: Exception) {
            downUntil = now() + DOWN_MS
            return if (e.message == "HTTP 404") Text.NotSaved else Text.Lost
        }
        val r = try { JSONObject(raw) } catch (_: Exception) { return Text.Lost }
        // Receipts Cloud 8178576282 change 2: only these three refusals save nothing. Any other ok:false keeps the request here.
        if (!r.optBoolean("ok", false)) return if (r.optString("error") in NOTHING_SAVED) Text.NotSaved else Text.Lost
        if (r.optString("requestId") != requestId && !r.has("same_as")) return Text.Lost       // not an answer to this request
        return Text.Saved(r.optString("state").trim().uppercase(), r.optString("reason").trim())
    }

    /** Which saved reports hold this receipt, in the Reader's answer shape, or null (then the Reader is asked). */
    fun reportState(number: String, tx: String = ""): JSONObject? = if (down() || !on()) null else try {
        pass()?.let { p -> reportState(JSONObject(call("shop_report_state", JSONObject().put("p_token", p).put("p_number", Lookup.digits(number))
            .also { if (tx.isNotBlank()) it.put("p_tx", tx) }))) }
    } catch (_: Exception) { downUntil = now() + DOWN_MS; null }

    /**
     * 114 (Receipts Cloud, 24ht-daily-report PR #38 8183389578): this tablet's count of saves the shop database doesn't have yet, into
     * shop.device_state (016, shop_device_notes), as the Receipts devices report theirs. While a device's last report says saves are
     * waiting, the database answers carefully. Numbers only: no notes, never a name, phone or amount. Sent when the count changes, else
     * at most every [STATE_EVERY_MS] ("still here"). False = not sent (off, not approved, no answer): asked again on the next pass.
     */
    @Volatile private var stateSent = -1
    @Volatile private var heldSent = -1
    @Volatile private var stateAt = 0L
    /** 132 (Receipts Cloud 8214143623, option a): [held] = finishes held for their past day that no person has dealt with, a number
     *  of its own beside `waiting` (`held` in p_state, for device_state once the database keeps it). Until then, and whenever it
     *  changes, also one note `past_day_held` with the number: no receipt, name, phone or amount. */
    fun deviceState(version: String, waiting: Int, held: Int = 0): Boolean {
        if (!on() || down()) return false
        val n = waiting.coerceIn(0, 999_999); val h = held.coerceIn(0, 999_999); val t = now()
        if (n == stateSent && h == heldSent && t - stateAt < STATE_EVERY_MS && t >= stateAt) return false
        val p = try { pass() } catch (_: Exception) { null } ?: return false
        return try {
            val noted = try { File(dir, HELD_NOTED_FILE).readText().trim().toInt() } catch (_: Exception) { 0 }   // last number noted (0 = none)
            val notes = JSONArray().also { if (h != noted) it.put(JSONObject().put("ago", "0").put("kind", "past_day_held").put("detail", h.toString())) }
            val r = JSONObject(call("shop_device_notes", JSONObject().put("p_token", p)
                .put("p_state", JSONObject().put("version", version.take(20)).put("waiting", n.toString()).put("held", h.toString()).put("signal", "false"))
                .put("p_notes", notes)))
            r.optBoolean("ok", false).also { if (it) { stateSent = n; heldSent = h; stateAt = t
                if (h != noted) runCatching { File(dir, HELD_NOTED_FILE).writeText(h.toString()) } } }
        } catch (_: Exception) { downUntil = now() + DOWN_MS; false }
    }

    private fun call(function: String, body: JSONObject): String = wire!!(function, body)
}

/** 119: thrown before any request to Google while it rests (106): callers treat it as Google not reachable, so nothing is lost. */
class GoogleRests : java.io.IOException("Google rests: the shop's database decides (MASTER paused or the final word)")
