package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * App updates from the shop database's own storage instead of Google Drive (24ht-daily-report PR #38, 8178273284 + 8178368099).
 *
 * Ask: POST {base}/functions/v1/app-builds {p_token, app: "sofia", channel, installed}. Answer: today's latest.json shape plus
 * `channel` and `links` (one storage address per piece, only when the build is newer). Database storage first; Drive (today's
 * path) whenever this can't give a whole, checked file: no function (404), `none`, not newer, another channel, a link outside
 * {base}/storage/, a piece that won't come, or no answer. A link that ran out is asked for again and the download goes on at the
 * piece it was at, but only for the very same build; if the newest build changed in between it starts again, never joining
 * pieces of two builds. This only fetches the file: every check before an install (size, SHA-256, same app, same key, higher
 * number) stays in [Updater].
 */
class StorageBuilds(
    private val base: String,                                     // the database address, no trailing slash
    private val channel: String,                                  // "samsung" (the SM-T820 tablet) or "phone"
    private val pass: () -> String?,                              // the approved device pass, or null
    private val http: (url: String, body: JSONObject?) -> Pair<Int, ByteArray>, // POST with body, GET without; never follows redirects
) {
    companion object {
        const val APP = "sofia"
        const val MAX_REASKS = 3
        private const val NOT_NEWER = "not newer"
        private const val NONE = "nothing published"
        fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        fun sha256(f: File): String = MessageDigest.getInstance("SHA-256").let { md ->
            f.inputStream().use { s -> val buf = ByteArray(1 shl 16); while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
            md.digest().joinToString("") { "%02x".format(it) }
        }
    }

    /** Why the database's storage wasn't used (then Drive is), for the log and the tests. */
    @Volatile var lastReason: String = ""; private set

    /** A newer build the database offers for this channel, or null (→ Drive). */
    fun offer(installed: Long): JSONObject? = try { ask(installed)?.takeIf { usable(it, installed) } } catch (e: Exception) { why("no answer: ${e.javaClass.simpleName}") }

    /** The last [offer] was answered, and there is nothing newer: not the same as no answer. */
    val nothingNewer: Boolean get() = lastReason == NOT_NEWER || lastReason == NONE

    /**
     * Downloads the newer build into [apk] and returns its answer (versionCode, versionName, size, sha256) for [Updater]'s checks,
     * or null when Drive should be used. Every piece is checked when the answer gives its SHA-256, the whole file always.
     */
    fun download(installed: Long, apk: File, progress: (Int) -> Unit = {}): JSONObject? {
        var m = offer(installed) ?: return null
        val names = m.getJSONArray("parts").length()
        val sums = m.optJSONArray("partSha256")
        var reasks = 0
        var i = 0
        try {
            apk.outputStream().use { out ->
                var received = 0L
                while (i < names) {
                    val link = m.getJSONArray("links").getString(i)
                    val (code, bytes) = http(link, null)
                    if (code in setOf(400, 401, 403, 404)) {           // a link that ran out: ask again for the same build
                        if (++reasks > MAX_REASKS) return why("piece ${i + 1} won't come")
                        val again = offer(installed) ?: return null
                        if (again.getLong("versionCode") != m.getLong("versionCode") || again.getString("sha256") != m.getString("sha256"))
                            return why("the newest build changed while downloading; starting again from Drive's or the next check")
                        m = again; continue
                    }
                    if (code != 200) return why("piece ${i + 1}: HTTP $code")
                    if (sums != null && sha256(bytes) != sums.getString(i)) return why("piece ${i + 1} damaged")
                    out.write(bytes); received += bytes.size; i++
                    progress((received * 100 / m.getLong("size").coerceAtLeast(1)).toInt().coerceIn(0, 100))
                }
            }
            if (apk.length() != m.getLong("size") || sha256(apk) != m.getString("sha256")) return why("file damaged")
            return m
        } catch (e: Exception) {
            return why("download stopped: ${e.javaClass.simpleName}")
        } finally {
            if (lastReason.isNotEmpty()) apk.delete()   // never leave half or damaged pieces behind
        }
    }

    private fun ask(installed: Long): JSONObject? {
        lastReason = ""
        val p = pass() ?: return why("device not approved")
        val (code, bytes) = http("$base/functions/v1/app-builds",
            JSONObject().put("p_token", p).put("app", APP).put("channel", channel).put("installed", installed))
        if (code == 404) return why("no function")
        if (code != 200) return why("HTTP $code")
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    private fun usable(m: JSONObject, installed: Long): Boolean {
        if (!m.optBoolean("ok", false)) return why("refused: ${m.optString("error")}") != null
        if (m.optString("channel") != channel) return why("answer for channel '${m.optString("channel")}'") != null // the other tablet's build
        if (m.optBoolean("none", false)) return why(NONE) != null
        if (m.optLong("versionCode", 0L) <= installed) return why(NOT_NEWER) != null
        val parts = m.optJSONArray("parts"); val links = m.optJSONArray("links")
        if (parts == null || links == null || parts.length() == 0 || parts.length() != links.length()) return why("pieces and links don't match") != null
        val sums = m.optJSONArray("partSha256")
        if (sums != null && sums.length() != parts.length()) return why("piece checks don't match") != null
        if ((0 until links.length()).any { !links.getString(it).startsWith("$base/storage/") }) return why("a link outside the database's storage") != null
        if (!m.optString("sha256").matches(Regex("[0-9a-f]{64}")) || m.optLong("size", 0L) <= 0) return why("no size or SHA-256") != null
        return true
    }

    private fun why(reason: String): JSONObject? { lastReason = reason; return null }
}
