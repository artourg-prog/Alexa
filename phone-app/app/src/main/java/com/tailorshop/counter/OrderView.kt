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
 * No snapshot (an older server answers DENIED to the phone key, no network, a reply that doesn't check out) = the tabs as
 * before, plus this device's own committed taps (exact Txn). Only Txns, counters and P/R come back: no names or phones.
 */
object OrderView {
    data class Pick(val seq: Long, val kind: String)
    data class View(val version: String, val orderSeq: Long, val viewOrderSeq: Long, val picks: Map<String, Pick>,
                    val settled: Map<String, Long> = emptyMap()) // txn -> actionSeq read back in MASTER

    const val UPDATING = "Updating…"

    private val TXN = Regex("^(r-[0-9a-f]{32}|old-[0-9a-fA-F-]{36})$")
    private val VERSION = Regex("^[a-f0-9]{64}$")

    /** The request: `ifVersion` lets an unchanged record answer UNCHANGED, without the picks. */
    fun request(secret: String, prior: View?): JSONObject = JSONObject().put("secret", secret).put("mode", "orderSnapshot")
        .also { if (prior != null) it.put("ifVersion", prior.version) }

    /** The view from one reply, or null when it can't be trusted (then the tabs are used as before). */
    fun parse(reply: JSONObject, prior: View?): View? {
        val version = reply.optString("version")
        val orderSeq = whole(reply, "orderSeq") ?: return null
        val viewSeq = whole(reply, "viewOrderSeq") ?: return null
        if (reply.optInt("schema", 0) != 1 || !VERSION.matches(version) || orderSeq < 0 || viewSeq < -1) return null
        val settled = settled(reply, orderSeq) ?: return null
        return when (reply.optString("result")) {
            // UNCHANGED: the same picks; the proof is replaced by this reply's (a read-back doesn't change the version).
            "UNCHANGED" -> prior?.takeIf { it.version == version && it.orderSeq == orderSeq }?.copy(viewOrderSeq = viewSeq, settled = settled)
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
    fun behind(v: View?) = v != null && (v.viewOrderSeq < 0 || v.picks.values.any { it.seq > v.viewOrderSeq })

    /** The ready rows that may be shown: only a pickup proven in MASTER for its exact Txn hides a row. */
    fun visible(orders: List<Order>, v: View?): List<Order> = if (v == null) orders else orders.filter { !issued(v, it.txn) }

    /** The list's age as the screen says it: behind = refreshing / unknown, never current. */
    fun age(age: ListAge.Status, v: View?): ListAge.Status =
        if (behind(v)) ListAge.Status(ListAge.Level.UNKNOWN, age.asOf, behind = true) else age
}
