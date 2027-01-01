package com.tailorshop.counter

import com.tailoring24.diagnostics.SupportPackets
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * 137 (remote-support-v1, PR #38 8237027680 / 8237034888): Sofia's problem report, through shop_device_diagnostics (033), as the other
 * apps send theirs. Only shapes, counts, versions and errors: never a name, a phone, a receipt number or a word somebody typed.
 *
 * One report waits on this device at a time and is never replaced while it can still arrive. A pass sends what waits, then asks whether
 * the shop asked for one (shop_report_asked, 116) and sends a fresh one if so; otherwise the day's own report goes once an evening.
 * The database closes the request itself. Without 116, or with no answer, nothing changes for anybody.
 */
class ProblemReport(
    private val dir: File,
    private val call: (String, JSONObject) -> String,          // blocking; throws when the database can't be reached
    private val pass: () -> String?,                           // this device's approved pass, or null
    private val snapshot: () -> JSONObject,                    // {records, events, truncated, waiting, captureState}
    private val app: String, private val build: Long, private val device: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class Result { NOTHING, SENT, LATER, WAITING }        // LATER = not reached (the job tries again); WAITING = not approved: kept

    companion object {
        const val PENDING = "problem-report-pending.json"
        const val STATE = "problem-report.json"
        const val EVENING_HOUR = 19
        const val KEEP_MS = 7 * 24 * 3600_000L                 // a request runs out after 7 days; an older report says nothing useful
        /** The database will never take this one, however often it is sent. */
        val HOPELESS = setOf("not a report", "too large", "bad hash", "conflict")
        private val SHOP: ZoneId = ZoneId.of("America/Los_Angeles")

        /** The latest 7 PM shop time at or before [ms]. */
        fun evening(ms: Long): Long = Instant.ofEpochMilli(ms).atZone(SHOP).let { t ->
            val at = t.toLocalDate().atTime(EVENING_HOUR, 0).atZone(SHOP); (if (t.isBefore(at)) at.minusDays(1) else at).toInstant().toEpochMilli() }
        fun due(lastMs: Long, nowMs: Long): Boolean = lastMs < evening(nowMs)

        /** Events as the report may carry them: an entry's own ID stays, a receipt number never goes. */
        fun clean(events: JSONArray): JSONArray = JSONArray().also { out ->
            for (i in 0 until events.length()) events.optJSONObject(i)?.let { e -> out.put(JSONObject(e.toString()).also { if (it.optString("ref").startsWith("receipt:")) it.put("ref", "") }) }
        }
        fun snapshot(events: JSONArray, metrics: Map<String, Long>, waiting: Int, nowMs: Long, unreadable: Boolean = false): JSONObject {
            val m = JSONObject(); metrics.forEach { (k, v) -> m.put(k, v) }
            val all = clean(events).put(JSONObject().put("at", nowMs).put("stage", "sofia_support_state")
                .put("outcome", if (unreadable) "local_unreadable" else "observed").put("ref", "").put("value", 0).put("metrics", m))
            return JSONObject().put("records", JSONArray()).put("events", all).put("truncated", unreadable)
                .put("captureState", if (unreadable) "LOCAL_UNREADABLE" else "OK").put("waiting", waiting)
        }
    }

    private val pendingFile = File(dir, PENDING)
    private val stateFile = File(dir, STATE)

    fun pending(): Boolean = pendingFile.isFile
    fun due(): Boolean = due(state().optLong("last"), now())

    /** Blocking; one at a time. [evening] = the day's own report may go now (the screen was left, or a job). */
    @Synchronized fun pass(evening: Boolean): Result {
        val p = try { pass.invoke() } catch (_: Exception) { return Result.LATER } ?: return Result.WAITING
        var sent = false
        try {
            when (drain(p)) { Result.SENT -> sent = true; Result.WAITING -> return Result.WAITING; else -> {} }
            if (asked(p) || evening && due()) {
                prepare()
                when (drain(p)) { Result.SENT -> sent = true; Result.WAITING -> return Result.WAITING; else -> {} }
            }
        } catch (_: Exception) { return Result.LATER }
        return if (sent) Result.SENT else Result.NOTHING
    }

    /** 116's answer. A database without it answers "no such function" (HTTP 404): as "no". */
    private fun asked(p: String): Boolean = try {
        JSONObject(call("shop_report_asked", JSONObject().put("p_token", p))).let { it.optBoolean("ok", false) && it.optBoolean("asked", false) }
    } catch (e: Exception) { if (e.message == "HTTP 404") false else throw e }

    private fun prepare() {
        val batch = UUID.randomUUID().toString(); val at = now()
        write(pendingFile, JSONObject().put("batch", batch).put("at", at).put("next", 0)
            .put("packets", SupportPackets.pack(snapshot(), batch, install(), app, build, at, device)))
    }

    /** Sends the waiting report from the part it had reached. NOTHING = none waits (or it was hopeless and is gone). Throws when not reached. */
    private fun drain(p: String): Result {
        if (!pendingFile.isFile) return Result.NOTHING
        val q = try { JSONObject(pendingFile.readText()) } catch (_: Exception) { pendingFile.delete(); return Result.NOTHING }
        val parts = q.optJSONArray("packets")
        if (parts == null || parts.length() == 0 || now() - q.optLong("at") > KEEP_MS) { pendingFile.delete(); return Result.NOTHING }
        for (i in q.optInt("next") until parts.length()) {
            val part = parts.getJSONObject(i)
            val r = JSONObject(call("shop_device_diagnostics", JSONObject().put("p_token", p).put("p_batch", q.getString("batch")).put("p_part", i)
                .put("p_parts", parts.length()).put("p_hash", part.getString("hash")).put("p_payload", part.getString("payload"))))
            if (!r.optBoolean("ok", false)) {
                if (r.optString("error") !in HOPELESS) return Result.WAITING
                pendingFile.delete(); return Result.NOTHING
            }
            write(pendingFile, q.put("next", i + 1))
        }
        write(stateFile, state().put("last", now())); pendingFile.delete()
        return Result.SENT
    }

    /** Settings → "Send diagnostics": a waiting report first, then a fresh one, whether or not one was asked for. SENT = the fresh one arrived whole. */
    @Synchronized fun sendNow(): Result = try {
        val p = pass.invoke()
        if (p == null || drain(p) == Result.WAITING) Result.WAITING else { prepare(); drain(p) }
    } catch (_: Exception) { Result.LATER }
    fun lastSent(): Long = state().optLong("last")

    private fun install(): String = state().optString("install").ifEmpty { UUID.randomUUID().toString().also { write(stateFile, state().put("install", it)) } }
    private fun state(): JSONObject = try { JSONObject(stateFile.readText()) } catch (_: Exception) { JSONObject() }
    private fun write(f: File, o: JSONObject) {
        val tmp = File(dir, f.name + ".tmp"); FileOutputStream(tmp).use { it.write(o.toString().toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(f)) throw java.io.IOException("not kept")
    }
}
