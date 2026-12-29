package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// The shop's new database (Supabase), read only, for the two things Sofia asked Google for that it can already answer:
//   - which live receipt a number means, before a finish scan is saved (shop_ready_contact; was Reader findReceipt);
//   - the Approved Workers names (shop_directory; was the list in finish-config.json).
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
        const val TIMEOUT_MS = 3_000            // a finish save never waits long for the database before the Reader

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
    fun refreshDirectory() {
        if (now() < directoryAfter || down()) return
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

    private fun call(function: String, body: JSONObject): String = wire!!(function, body)
}
