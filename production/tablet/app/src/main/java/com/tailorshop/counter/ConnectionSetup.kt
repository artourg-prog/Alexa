package com.tailorshop.counter

import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/** Owner-selected connection settings, stored together so an interrupted import keeps the previous connection. */
object ConnectionSetup {
    private const val FILE = "connection-setup.json"
    const val MAX_BYTES = 32 * 1024

    fun section(dir: File, name: String): JSONObject? {
        val file = File(dir, FILE)
        if (!file.isFile) return null
        return JSONObject(AtomicFile(file).openRead().bufferedReader().use { it.readText() }).getJSONObject(name)
    }

    fun validate(config: JSONObject) {
        require(config.getString("kind") == "sofia-connection-v1")
        val key = config.getJSONObject("google")
        require(key.getString("type") == "service_account")
        require(key.getString("client_email") ==
                "alexa-sheet-reader@tailor-shop-alexa-261026.iam.gserviceaccount.com")
        val pem = key.getString("private_key")
        val der = Base64.getMimeDecoder().decode(pem.replace("\\n", "\n")
            .replace(Regex("-----[A-Z ]+-----"), "").trim())
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
        val finish = config.getJSONObject("finish")
        require(finish.getString("url").matches(Regex("https://script\\.google\\.com/macros/s/[A-Za-z0-9_-]+/exec")))
        require(finish.getString("secret").matches(Regex("[0-9a-f]{64}")))
        val workers = finish.getJSONArray("workers")
        require(workers.length() > 0)
        for (i in 0 until workers.length()) require(workers.getString(i).trim().isNotEmpty())
    }

    fun install(dir: File, bytes: ByteArray) {
        require(bytes.size <= MAX_BYTES)
        val config = JSONObject(bytes.toString(Charsets.UTF_8).trimStart('\uFEFF'))
        validate(config)
        val file = AtomicFile(File(dir, FILE))
        val stream = file.startWrite()
        try {
            stream.write(config.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }
}
