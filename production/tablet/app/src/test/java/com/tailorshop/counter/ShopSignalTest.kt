package com.tailorshop.counter

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** 116: the database push (016 shop-news) and no timers (Art 8197766186). */
class ShopSignalTest {
    private fun b(event: String) = JSONObject().put("topic", "realtime:shop-news").put("event", "broadcast")
        .put("payload", JSONObject().put("event", event).put("payload", JSONObject())).toString()

    @Test fun readsOnlyTheShopNews() {
        for (e in listOf("receipts", "reports", "scans", "pickups", "messages", "updates")) assertEquals(e, ShopSignal.read(b(e)))
        assertEquals("", ShopSignal.read(b("something-else")))
        assertEquals("", ShopSignal.read(JSONObject().put("topic", "realtime:other").put("event", "broadcast").put("payload", JSONObject().put("event", "receipts")).toString()))
        assertEquals("joined", ShopSignal.read("""{"topic":"realtime:shop-news","event":"phx_reply","ref":"1","payload":{"status":"ok"}}"""))
        assertEquals("", ShopSignal.read("""{"topic":"realtime:shop-news","event":"phx_reply","ref":"b","payload":{"status":"ok"}}"""))
        assertEquals("closed", ShopSignal.read("""{"topic":"realtime:shop-news","event":"phx_reply","ref":"1","payload":{"status":"error"}}"""))
        assertEquals("closed", ShopSignal.read("""{"topic":"realtime:shop-news","event":"phx_close","payload":{}}"""))
        assertEquals("", ShopSignal.read("not json"))
    }

    @Test fun joinsThePublicTopicAndIsOffWithoutAnAddress() {
        val j = JSONObject(ShopSignal.JOIN)
        assertEquals("realtime:shop-news", j.getString("topic")); assertEquals("phx_join", j.getString("event"))
        assertFalse(j.getJSONObject("payload").getJSONObject("config").getBoolean("private"))
        assertFalse(ShopSignal("", "", {}).on())
    }

    @Test fun noUpdateAlarmAndNoDataRefreshOnATimer() {
        val src = File("src/main/java").walkTopDown().filter { it.extension in setOf("kt", "java") }.associate { it.name to it.readText() }
        assertFalse("an update alarm is set", src.getValue("Updater.kt").contains("setExact"))
        assertFalse("the ticker syncs with nothing waiting", Regex("""Updater\.confirmIntent[^\n]*\n\s*synchronizeQueues\(\)""").containsMatchIn(src.getValue("TouchActivity.kt")))
    }
}
