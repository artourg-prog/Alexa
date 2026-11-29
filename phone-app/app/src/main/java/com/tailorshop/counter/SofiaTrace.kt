package com.tailorshop.counter

import com.tailoring24.diagnostics.OperationTrace
import org.json.JSONObject

/** Metadata only: no customer text, voice, credential, URL or phone/receipt query. */
object SofiaTrace {
    fun <T> work(stage: String, block: () -> T): T {
        val trace = OperationTrace.beginStage(stage, "")
        try { return block().also { trace.outcome("answered") } }
        catch (e: Exception) { trace.failed(e); OperationTrace.network("sofia_failure", ""); throw e }
    }
    fun post(stage: String, body: JSONObject, block: () -> JSONObject): JSONObject {
        val ref = body.optString("requestId", body.optString("scanId", body.optString("opId")))
        val mode = body.optString("mode").takeIf { it in setOf("addScan", "scanStatus", "pickup", "receiptReportStatus", "pickupRequest", "pickupStatus", "pickupCommit", "orderSnapshot") } ?: "other"
        val trace = OperationTrace.beginStage(stage + "_" + mode, ref)
        try {
            return block().also { result ->
                if (result.optString("result") in setOf("DENIED", "ERROR", "BAD_REQUEST")) trace.outcome("refused")
                else trace.reply(result)
            }
        } catch (e: Exception) { trace.failed(e); OperationTrace.network("sofia_failure", ""); throw e }
    }
    fun error(message: String) {
        val category = when {
            message.startsWith("Pickup connection") -> "pickup_connection"
            message.contains("no access", ignoreCase = true) -> "orders_access"
            message.contains("refresh", ignoreCase = true) || message.contains("internet", ignoreCase = true) -> "orders_refresh"
            message.contains("ambiguous", ignoreCase = true) -> "ambiguous_order"
            message.contains("changed", ignoreCase = true) -> "changed_order"
            message.contains("saved", ignoreCase = true) -> "save_blocked"
            else -> "request"
        }
        OperationTrace.mark("sofia_error_" + category, "", "failed", 0)
    }
}
