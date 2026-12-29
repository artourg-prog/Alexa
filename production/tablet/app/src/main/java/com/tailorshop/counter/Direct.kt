package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

// The shop's new database (Supabase), read only, for the two things Sofia asked Google for that it can already answer:
//   - which live receipt a number means, before a finish scan is saved (shop_ready_contact; was Reader findReceipt);
//   - the Approved Workers names (shop_directory; was the list in finish-config.json).
// Google stays the fallback: when the database is off, not approved yet, or doesn't answer, Sofia does exactly what it did
// before. Nothing here writes a receipt, a scan or a text.
//
// direct-config.json ({"url": the database address, "publicKey": its public key}) is put in app storage over USB, like the
// other configs: never in git or the APK. Without it this is off. The tablet makes its own pass once (32 random bytes, kept
// in app storage, never shown or logged); the database keeps only its hash and answers after the shop approves the device.
class Direct(
    private val dir: File,
    private val wire: ((String, JSONObject) -> String)? = null, // tests: a fake database
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val DEVICE_NAME = "SM-T820 Sofia"
        const val ASK_AGAIN_MS = 60_000L        // while waiting for approval, ask at most once a minute
        const val DIRECTORY_EVERY_MS = 10 * 60_000L
        const val DOWN_MS = 60_000L             // after a failed call, go straight to Google for a minute
        private const val TIMEOUT_MS = 3_000    // a finish save never waits long for the database before the Reader

        /** shop_ready_contact reply → the txId to bind. Only exactly one live, not voided receipt binds; 0 or 2+ leave it
         *  unbound for the Reader to decide, the same rule as [Finishes.resolution]. Null = no answer (use the Reader). */
        fun resolution(reply: JSONObject): Finishes.Resolution? {
            if (!reply.optBoolean("ok", false)) return null
            val a = reply.optJSONArray("receipts") ?: return null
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

        fun sha256(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private val configFile = File(dir, "direct-config.json")
    private val passFile = File(dir, "direct-pass")
    private val stateFile = File(dir, "direct-state")
    private val workersFile = File(dir, "direct-workers.json")
    @Volatile private var askAfter = 0L
    @Volatile private var directoryAfter = 0L
    @Volatile private var downUntil = 0L

    /** True while the last call failed less than a minute ago: callers go straight to Google. */
    fun down(): Boolean = now() < downUntil

    fun on(): Boolean = wire != null || configFile.isFile

    /** The live receipts behind a number, or null when the database can't say (off, waiting, unreachable, refused). */
    fun resolve(number: String): Finishes.Resolution? = if (down()) null else try {
        pass()?.let { p -> resolution(JSONObject(call("shop_ready_contact", JSONObject().put("p_token", p).put("p_number", Lookup.digits(number))))) }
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
            val p = pass() ?: return
            directoryAfter = now() + DIRECTORY_EVERY_MS
            val names = workers(JSONObject(call("shop_directory", JSONObject().put("p_token", p)))) ?: return
            val tmp = File(dir, "direct-workers.tmp")
            tmp.writeText(JSONObject().put("workers", JSONArray(names)).put("savedMs", now()).toString())
            if (!tmp.renameTo(workersFile)) tmp.delete()
        } catch (_: Exception) { downUntil = now() + DOWN_MS }
    }

    /** This tablet's pass once the database has approved it, else null (asking again at most once a minute). */
    @Synchronized private fun pass(): String? {
        if (!on()) return null
        val pass = passFile.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: run {
            val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val made = b.joinToString("") { "%02x".format(it) }
            passFile.writeText(made); stateFile.delete(); made
        }
        if (stateFile.isFile && stateFile.readText().trim() == "APPROVED") return pass
        if (now() < askAfter) return null
        askAfter = now() + ASK_AGAIN_MS
        val state = JSONTokener(call("shop_device_ask", JSONObject().put("p_name", DEVICE_NAME).put("p_token_hash", sha256(pass))))
            .nextValue().toString()
        stateFile.writeText(state)
        return if (state == "APPROVED") pass else null
    }

    private fun call(function: String, body: JSONObject): String {
        wire?.let { return it(function, body) }
        val cfg = JSONObject(configFile.readText())
        val c = URL(cfg.getString("url").trimEnd('/') + "/rest/v1/rpc/" + function).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = TIMEOUT_MS; c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = false
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("apikey", cfg.getString("publicKey"))
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) throw Exception("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
}
