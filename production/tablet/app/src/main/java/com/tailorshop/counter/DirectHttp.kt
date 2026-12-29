package com.tailorshop.counter

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The shop database's HTTP calls, in plain Kotlin so a test on the Mac runs the very code the tablet runs (rehearsal "Google off",
 * 24ht-receipts 8178888694). Redirects are never followed. [base] has no trailing slash; [key] is the apps' public key.
 */
class DirectHttp(private val base: String, private val key: String) {
    /** POST {base}/rest/v1/rpc/{function}. Throws IOException("HTTP n") for anything but 200. */
    fun rpc(function: String, body: JSONObject, timeoutMs: Int): String {
        val c = URL("$base/rest/v1/rpc/$function").openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs; c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("apikey", key)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    /** POST with a JSON body (a function, with the public key) or GET without (a storage link): code and bytes. */
    fun fetch(url: String, body: JSONObject?): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 8_000; c.readTimeout = 30_000
            if (body != null) {
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("apikey", key); c.setRequestProperty("Authorization", "Bearer $key")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            return code to (if (code == 200) c.inputStream.use { it.readBytes() } else ByteArray(0))
        } finally { c.disconnect() }
    }

    /** What Sofia's reads, scans, texts and taps use: the long list read waits 8 s, everything else [Direct.TIMEOUT_MS]. */
    fun wire(): (String, JSONObject) -> String = { f, b -> rpc(f, b, if (f in setOf("shop_sofia_orders", "shop_put_scan")) 8_000 else Direct.TIMEOUT_MS) }
}
