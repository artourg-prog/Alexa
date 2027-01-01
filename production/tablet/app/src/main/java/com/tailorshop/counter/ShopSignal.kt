package com.tailorshop.counter

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 116 (Art 8197766186: "no checks on a timer, Supabase pushes"): the shop database's empty "something changed" signal
 * (016: topic shop-news; events receipts / reports / scans / pickups / updates). It carries no shop data: Sofia then reads
 * the usual way. Open only while the counter screen is showing. Same protocol as Active Orders' DirectSignal.
 */
class ShopSignal(private val url: String, private val key: String, private val news: (String) -> Unit) {
    private val client = OkHttpClient.Builder().pingInterval(BEAT_S, TimeUnit.SECONDS).build()
    private val beats = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "shop-signal").apply { isDaemon = true } }
    @Volatile private var socket: WebSocket? = null
    @Volatile var joined = false; private set

    fun on() = url.isNotEmpty() && key.isNotEmpty()

    @Synchronized fun open() {
        if (socket != null || !on()) return
        val ws = url.trimEnd('/').replaceFirst(Regex("^http"), "ws") + "/realtime/v1/websocket?vsn=1.0.0&apikey=" + key
        socket = client.newWebSocket(Request.Builder().url(ws).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(JOIN); beat(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                when (val what = read(text)) {
                    "" -> {}
                    "closed" -> { webSocket.cancel(); gone(webSocket) }
                    "joined" -> { joined = true; news(what) }
                    else -> news(what)
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); gone(webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { gone(webSocket) }
        })
    }

    /** Keeps the open connection alive (Supabase drops a channel without it); never reads shop data. Stops with the connection. */
    private fun beat(ws: WebSocket) {
        beats.schedule({ if (ws === socket && ws.send(HEARTBEAT)) beat(ws) }, BEAT_S, TimeUnit.SECONDS)
    }

    @Synchronized private fun gone(ws: WebSocket) { if (ws === socket) { socket = null; joined = false; news("lost") } }

    @Synchronized fun close() { socket?.close(1000, null); socket = null; joined = false }

    companion object {
        const val BEAT_S = 25L
        const val HEARTBEAT = "{\"topic\":\"phoenix\",\"event\":\"heartbeat\",\"payload\":{},\"ref\":\"b\"}"
        val NEWS = setOf("receipts", "reports", "scans", "pickups", "messages", "updates")
        val JOIN: String = JSONObject().put("topic", "realtime:shop-news").put("event", "phx_join").put("ref", "1").put("join_ref", "1")
            .put("payload", JSONObject().put("config", JSONObject().put("broadcast", JSONObject().put("ack", false).put("self", false))
                .put("presence", JSONObject().put("enabled", false)).put("private", false))).toString()

        /** "joined", "closed", one of [NEWS], or "" for anything else. */
        fun read(text: String): String = runCatching {
            val o = JSONObject(text); val p = o.optJSONObject("payload")
            if (o.optString("topic") != "realtime:shop-news") return ""
            when (o.optString("event")) {
                "phx_reply" -> if (p?.optString("status") == "ok") { if (o.optString("ref") == "1") "joined" else "" } else "closed"
                "phx_error", "phx_close" -> "closed"
                "broadcast" -> p?.optString("event")?.takeIf { it in NEWS } ?: ""
                else -> ""
            }
        }.getOrDefault("")
    }
}
