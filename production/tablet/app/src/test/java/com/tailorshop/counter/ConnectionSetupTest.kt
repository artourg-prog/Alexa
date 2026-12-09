package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.Base64

class ConnectionSetupTest {
    private fun valid(): JSONObject {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val key = JSONObject().put("type", "service_account")
            .put("client_email", "alexa-sheet-reader@tailor-shop-alexa-261026.iam.gserviceaccount.com")
            .put("private_key", "-----BEGIN PRIVATE KEY-----\n" +
                Base64.getEncoder().encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----")
        val finish = JSONObject().put("url", "https://script.google.com/macros/s/test_reader/exec")
            .put("secret", "a".repeat(64)).put("workers", JSONArray(listOf("Test Worker")))
        return JSONObject().put("kind", "sofia-connection-v1").put("google", key).put("finish", finish)
    }

    @Test fun acceptsCompleteConnection() {
        ConnectionSetup.validate(valid())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAnotherGoogleAccount() {
        val config = valid()
        config.getJSONObject("google").put("client_email", "other@example.com")
        ConnectionSetup.validate(config)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUntrustedReportAddress() {
        val config = valid()
        config.getJSONObject("finish").put("url", "https://example.com/reader")
        ConnectionSetup.validate(config)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsConnectionWithoutWorkers() {
        val config = valid()
        config.getJSONObject("finish").put("workers", JSONArray())
        ConnectionSetup.validate(config)
    }
}
