package com.tailorshop.counter

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Tells the shop's own database (Supabase) about a finished job at the moment Sofia sends it to Google, so the Daily Report
 * tablet knows it in under a second, and may use it once Google's yes is passed on. Google's answer stays the only one Sofia goes by: nothing here is waited for, and a failure
 * changes nothing. The tablet holds only its own pass, which works once the shop approves the tablet. Off without the address.
 */
class DirectScan(
    private val prefs: SharedPreferences, private val lock: (String) -> String, private val open: (String) -> String,
    private val clock: () -> Long = System::currentTimeMillis, private val wire: (String, JSONObject) -> String,
) {
    private var askAfter = 0L

    /** This tablet's pass once the shop has approved it, else null (asking again at most once a minute). Blocking; may throw. */
    @Synchronized fun approvedPass(): String? {
        val pass = pass()
        if (prefs.getString("state", "") != "APPROVED" && clock() >= askAfter) {
            askAfter = clock() + 60_000
            val ask = JSONObject().put("p_name", android.os.Build.MODEL + " Sofia").put("p_token_hash", hash(pass))
            prefs.edit().putString("state", JSONTokener(wire("shop_device_ask", ask)).nextValue().toString()).apply()
        }
        return if (prefs.getString("state", "") == "APPROVED") pass else null
    }

    /** Blocking. True when the database has the scan. Never throws. */
    @Synchronized fun tell(i: Finishes.Item, google: String = ""): Boolean = try {
        val pass = approvedPass()
        if (pass == null) false else {
            val r = JSONObject(wire("shop_put_scan", JSONObject().put("p_token", pass).put("p_scan", scan(i, google))))
            if (!r.optBoolean("ok") && r.optString("error") != "not a scan") prefs.edit().putString("state", "").apply() // switched off
            r.optString("result") in setOf("saved", "already")
        }
    } catch (e: Exception) { false } catch (e: LinkageError) { false }

    private fun pass(): String = open(prefs.getString("pass_enc", "").orEmpty()).ifEmpty {
        hex(ByteArray(32).also { SecureRandom().nextBytes(it) })
            .also { prefs.edit().putString("pass_enc", lock(it)).putString("state", "").commit() }
    }

    companion object {
        fun scan(i: Finishes.Item, google: String = ""): JSONObject = JSONObject().put("scanId", i.scanId).put("worker", i.worker).put("receipt", i.receipt)
            .put("txId", i.expectedTx).put("scannedAt", i.scannedAt).put("source", "sofia").also { if (google.isNotEmpty()) it.put("google", google) }

        /** Google's answer as passed on: only its yes lets the tablet use the scan. "" = not decided yet. */
        fun answer(scan: String) = when (scan) { "ACCEPTED", "ADDED", "ALREADY" -> "yes"; "REJECTED", "HELD" -> "no"; else -> "" }

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun hash(s: String) = hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))

        private fun on() = BuildConfig.DIRECT_URL.isNotEmpty() && BuildConfig.DIRECT_PUBLIC_KEY.isNotEmpty()
        @Volatile private var one: DirectScan? = null
        /** One per app: the scans and the reads share the pass, its approval and the once-a-minute ask. */
        @Synchronized private fun shared(ctx: Context): DirectScan = one ?: DirectScan(ctx.applicationContext
            .getSharedPreferences("direct_scans", Context.MODE_PRIVATE), ::encrypt, ::decrypt, wire = { f, b -> post(f, b) }).also { one = it }

        /** The receipt lookup and workers list (107): same device and pass, short timeouts. Off (Google only) when no address. */
        fun reads(ctx: Context): Direct = if (!on()) Direct(ctx.applicationContext.filesDir) else {
            val d = shared(ctx)
            Direct(ctx.applicationContext.filesDir, wire = http.wire(), pass = { d.approvedPass() })
        }

        /** 137: the problem report's calls (033, 116): same device and pass. Null when this build has no address. */
        fun support(ctx: Context): Pair<() -> String?, (String, JSONObject) -> String>? = if (!on()) null else {
            val d = shared(ctx)
            Pair({ d.approvedPass() }, { f, b -> post(f, b, 20_000) })
        }

        /** App updates from the database's storage (StorageBuilds): same device and pass. Null when this build has no address. */
        fun storageBuilds(ctx: Context, channel: String): StorageBuilds? = if (!on()) null else {
            val d = shared(ctx)
            StorageBuilds(BuildConfig.DIRECT_URL.trimEnd('/'), channel, { runCatching { d.approvedPass() }.getOrNull() }, http::fetch)
        }

        /** The one the app uses: its own thread, so Google's request is never behind it. Null when off. */
        fun start(ctx: Context): ((Finishes.Item, String) -> Unit)? {
            if (!on()) return null
            val d = shared(ctx)
            val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "direct-scan").apply { isDaemon = true } }
            return { i, google -> thread.execute { val t = System.currentTimeMillis(); val ok = d.tell(i, google)
                Log.i("TailorCounter", "direct scan $google ${if (ok) "saved" else "left to Google"} in ${System.currentTimeMillis() - t} ms") } }
        }

        private val http by lazy { DirectHttp(BuildConfig.DIRECT_URL.trimEnd('/'), BuildConfig.DIRECT_PUBLIC_KEY) }
        private fun post(function: String, body: JSONObject): String = http.rpc(function, body, 8_000)
        private fun post(function: String, body: JSONObject, timeoutMs: Int): String = http.rpc(function, body, timeoutMs)

        private const val ALIAS = "24ht_sofia_direct"
        private fun key(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            }.generateKey()
        }
        private fun encrypt(s: String): String {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            return Base64.encodeToString(byteArrayOf(c.iv.size.toByte()) + c.iv + c.doFinal(s.toByteArray()), Base64.NO_WRAP)
        }
        private fun decrypt(s: String): String = if (s.isEmpty()) "" else try {
            val b = Base64.decode(s, Base64.NO_WRAP); val n = b[0].toInt()
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 1, n)) }
                .doFinal(b, 1 + n, b.size - 1 - n).toString(Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }
}
