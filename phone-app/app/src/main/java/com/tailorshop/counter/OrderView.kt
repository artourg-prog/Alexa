package com.tailorshop.counter

import org.json.JSONObject

/**
 * The Pickups server's order record, as `orderSnapshot` reports it (Pickups-Builder #8, contract 6911991764), read before the
 * published tabs. Two rules:
 *  1. a `P` in `picks` is recorded intent, not MASTER (6912142150). A row is hidden only when `settled` has the same
 *     `[txn, actionSeq]` as that `P` (MASTER read back for exactly that action, 6912260466); a `P` without that proof stays on
 *     screen as "Updating…" with no Pickup button and is never shown as Ready. Never by receipt number. `settled` absent =
 *     no proof. The tabs can keep such a row for good (v38's projection never binds a number MASTER holds twice);
 *  2. while `viewOrderSeq` < 0 (unknown) or any pick is newer than it, the tabs are behind: the list's state is shown as
 *     refreshing / unknown, since a picked-up order may still read Ready and a Put back order may not be there yet.
 * Until this device has ever had a good answer, no snapshot (an older server answers DENIED to the phone key) = the tabs as
 * before, plus this device's own committed taps (exact Txn). Once it has (6912364592), any failed, refused or malformed read
 * is temporary: the last view is kept only as a hint (its P's become "Updating…", its proof is dropped) and the list is shown
 * as refreshing / unknown until a good read; with no last view the whole list is. Only Txns, counters and P/R come back.
 */
object OrderView {
    data class Pick(val seq: Long, val kind: String)
    data class View(val version: String, val orderSeq: Long, val viewOrderSeq: Long, val picks: Map<String, Pick>,
                    val settled: Map<String, Long> = emptyMap(), // txn -> actionSeq read back in MASTER
                    val stale: Boolean = false) // the last read failed: a hint only, never current, no proof

    /** One orderSnapshot read: a good answer, the endpoint not offered to this key (DENIED), or a failure / bad reply. */
    sealed class Read { data class Answer(val view: View) : Read(); object Unsupported : Read(); object Failed : Read() }

    /** The view after a read failed once the endpoint has answered: no proof, behind, the prior picks only as hints. */
    fun degrade(prior: View?): View = prior?.copy(settled = emptyMap(), stale = true) ?: View("", 0, -1, emptyMap(), stale = true)

    /**
     * Keeps the view across reads. [seen] = the endpoint has ever answered on this device (kept in a file, so a restart
     * during an outage doesn't fall back to the tabs alone).
     * Reads overlap (Find / reopen on one thread, Picked up on another), so a late answer must not undo a newer one
     * (Alexa Cloud 6912690362, Codex 6912708280): each read takes a [begin] ticket when it starts; a read that started before
     * the last one applied is dropped, whatever it says; and an answer whose record (orderSeq) is older than the view's
     * (a good view or a stale hint kept from one) is dropped too. A dropped read changes nothing.
     */
    class Tracker(private val seenFile: java.io.File?) {
        @Volatile var view: View? = null; private set
        @Volatile var seen: Boolean = seenFile?.isFile == true; private set
        private var issued = 0L
        private var applied = 0L

        /** Call when a read starts, before its request is sent. */
        @Synchronized fun begin(): Long = ++issued

        @Synchronized fun apply(read: Read, ticket: Long = begin()): View? {
            if (ticket < applied) return view                                       // started before the read now shown
            val shown = view
            if (read is Read.Answer && shown != null && shown.version.isNotEmpty() && read.view.orderSeq < shown.orderSeq) return view
            applied = ticket
            view = when (read) {
                is Read.Answer -> { if (!seen) { seen = true; runCatching { seenFile?.writeText("1") } }; read.view }
                else -> if (seen) degrade(view) else null // never answered here: the legacy tabs, as before
            }
            return view
        }
    }

    const val UPDATING = "Updating…"

    private val TXN = Regex("^(r-[0-9a-f]{32}|old-[0-9a-fA-F-]{36})$")
    private val VERSION = Regex("^[a-f0-9]{64}$")

    /** The request: `ifVersion` lets an unchanged record answer UNCHANGED, without the picks. */
    fun request(secret: String, prior: View?): JSONObject = JSONObject().put("secret", secret).put("mode", "orderSnapshot")
        .also { if (prior != null && prior.version.isNotEmpty()) it.put("ifVersion", prior.version) }

    /** The view from one reply, or null when it can't be trusted (then the tabs are used as before). */
    fun parse(reply: JSONObject, prior: View?): View? {
        val version = reply.optString("version")
        val orderSeq = whole(reply, "orderSeq") ?: return null
        val viewSeq = whole(reply, "viewOrderSeq") ?: return null
        if (reply.optInt("schema", 0) != 1 || !VERSION.matches(version) || orderSeq < 0 || viewSeq < -1) return null
        val settled = settled(reply, orderSeq) ?: return null
        return when (reply.optString("result")) {
            // UNCHANGED: the same picks; the proof is replaced by this reply's (a read-back doesn't change the version).
            "UNCHANGED" -> prior?.takeIf { it.version == version && it.orderSeq == orderSeq }?.copy(viewOrderSeq = viewSeq, settled = settled, stale = false)
            "OK" -> {
                val a = reply.optJSONArray("picks") ?: return null
                val picks = HashMap<String, Pick>()
                for (i in 0 until a.length()) {
                    val p = a.optJSONArray(i) ?: return null
                    if (p.length() != 4) return null
                    val txn = p.optString(0); val seq = p.opt(1); val kind = p.optString(2)
                    if (!TXN.matches(txn) || txn in picks || seq !is Number || seq.toDouble() != seq.toLong().toDouble()) return null
                    if (seq.toLong() < 1 || seq.toLong() > orderSeq || kind !in setOf("P", "R")) return null
                    picks[txn] = Pick(seq.toLong(), kind)
                }
                View(version, orderSeq, viewSeq, picks, settled)
            }
            else -> null
        }
    }

    /** `settled` as txn -> actionSeq; absent = empty (no proof); anything malformed = null (the whole reply is not used). */
    private fun settled(reply: JSONObject, orderSeq: Long): Map<String, Long>? {
        if (!reply.has("settled")) return emptyMap()
        val a = reply.optJSONArray("settled") ?: return null
        val out = HashMap<String, Long>()
        for (i in 0 until a.length()) {
            val p = a.optJSONArray(i) ?: return null
            if (p.length() != 2) return null
            val txn = p.optString(0); val seq = p.opt(1)
            if (!TXN.matches(txn) || txn in out || seq !is Number || seq.toDouble() != seq.toLong().toDouble()) return null
            if (seq.toLong() < 1 || seq.toLong() > orderSeq) return null
            out[txn] = seq.toLong()
        }
        return out
    }

    private fun whole(o: JSONObject, key: String): Long? {
        val v = o.opt(key) as? Number ?: return null
        return v.toLong().takeIf { it.toDouble() == v.toDouble() }
    }

    /** Rule 1: recorded as picked up by its exact Txn (intent; see [issued] for the proof). */
    fun picked(v: View?, txn: String) = v != null && txn.isNotEmpty() && v.picks[txn]?.kind == "P"

    /** Picked up AND read back in MASTER for that same action: only then is the row hidden. */
    fun issued(v: View?, txn: String) = picked(v, txn) && v!!.settled[txn] == v.picks.getValue(txn).seq

    /** Recorded but not proven in MASTER yet: shown as [UPDATING], no Pickup button. */
    fun pending(v: View?, txn: String) = picked(v, txn) && !issued(v, txn)

    /** Rule 2: the published tabs don't reflect every pickup / Put back yet. */
    fun behind(v: View?) = v != null && (v.stale || v.viewOrderSeq < 0 || v.picks.values.any { it.seq > v.viewOrderSeq })

    /** The ready rows that may be shown: only a pickup proven in MASTER for its exact Txn hides a row. */
    fun visible(orders: List<Order>, v: View?): List<Order> = if (v == null) orders else orders.filter { !issued(v, it.txn) }

    /** The list's age as the screen says it: behind = refreshing / unknown, never current. */
    fun age(age: ListAge.Status, v: View?): ListAge.Status =
        if (behind(v)) ListAge.Status(ListAge.Level.UNKNOWN, age.asOf, behind = true) else age
}
