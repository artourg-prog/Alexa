package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 115 (database 086): every number's last 4, and shop_sofia_find first with today's search behind it. Made-up orders only. */
class Last4FindTest {
    private val dir: File = Files.createTempDirectory("last4").toFile()
    private val calls = mutableListOf<String>()
    private var findReply: () -> String = { "" }
    private val asOf = 1798588800000L
    private fun order(n: String, state: String, last4: String, all: List<String>?) = JSONObject()
        .put("tx_id", "r-$n").put("number", n).put("date", "12/20/26").put("tailor", "").put("work", "hem").put("state", state)
        .put("customer", "Test $n").put("phone_last4", last4).put("account", "").put("promised", "").put("payment", "Due")
        .put("total_cents", 2550).put("day_only", false).put("collected_at", JSONObject.NULL)
        .also { o -> all?.let { o.put("phone_last4s", JSONArray(it)) } }
    private val orders = JSONArray()
        .put(order("9999101", "READY", "0101", listOf("0101")))
        .put(order("9999102", "READY", "0102", listOf("0102", "0101")))          // two numbers: today only the second
        .put(order("9999103", "NOT_READY", "0190", listOf("0190", "0106")))       // a store order: the client on the address line
        .put(order("9999104", "READY", "0104", null))                             // a database without 086
    private fun db() = Direct(dir, wire = { fn, body ->
        calls += fn
        when (fn) {
            "shop_sofia_orders" -> JSONObject().put("ok", true).put("snap", "O1").put("as_of", asOf).put("orders", orders).toString()
            "shop_sofia_find" -> { assertEquals("0101", body.getJSONObject("p_body").getString("last4")); findReply() }
            else -> error(fn)
        }
    }, pass = { "a".repeat(64) }, now = { 1_000_000L })
    private fun found(lists: Sheets.Lists, last4: String) = Lookup.find(Query.Last4(last4), Lookup.parseOrders(lists.rows)).map { it.receipt }.sorted()

    @Test fun everyNumbersLast4IsFoundAndTodaysStillIs() {
        val l = db().orders()!!
        assertEquals(listOf("9999101", "9999102"), found(l, "0101"))   // the first of two numbers: missed before 115
        assertEquals(listOf("9999102"), found(l, "0102"))
        assertEquals(listOf("9999103"), found(l, "0106"))              // the store order's client
        assertEquals(listOf("9999103"), found(l, "0190"))              // by the store's number, as before
        assertEquals(listOf("9999104"), found(l, "0104"))              // without 086: as before
        assertEquals(emptyList<String>(), found(l, "0999"))
    }

    @Test fun googlesFullPhonesMatchAsBefore() {
        assertEquals(listOf("0101"), Lookup.last4s("(702) 555-0101"))
        assertEquals(listOf("0102", "0101"), Lookup.last4s("0102 0101"))
        assertEquals(emptyList<String>(), Lookup.last4s("12"))
        assertEquals("…0102 · …0101", Lookup.prettyPhone("0102 0101"))
        assertEquals("…0101", Lookup.prettyPhone("0101"))
        assertEquals("(702) 555-0101", Lookup.prettyPhone("7025550101"))
    }

    @Test fun theOrderIndexFindsEveryNumberToo() {
        val idx = OrderIndex.parse(db().orders()!!.index!!)
        assertEquals(listOf("9999102", "9999101"), OrderIndex.find("0101", idx).map { it.receipt })
    }

    @Test fun findAsksOnlyForTheMatchesAndGivesNullWhenItCannotAnswer() {
        findReply = { JSONObject().put("ok", true).put("as_of", asOf).put("last4", "0101").put("orders", JSONArray().put(orders.get(0)).put(orders.get(1))).toString() }
        assertEquals(listOf("9999101", "9999102"), found(db().find("0101")!!, "0101"))
        assertEquals(listOf("shop_sofia_find"), calls)
        findReply = { throw java.net.SocketTimeoutException("3 s") }            // no answer in time: today's search
        assertNull(db().find("0101"))
        findReply = { JSONObject().put("ok", false).put("error", "no copy").toString() }
        assertNull(db().find("0101"))
        findReply = { JSONObject().put("code", "PGRST202").put("message", "not found").toString() }   // a database without 086
        assertNull(db().find("0101"))
        calls.clear(); assertNull(db().find("101")); assertEquals(emptyList<String>(), calls)
        // a failed find never marks the database down: the whole list still reads
        findReply = { throw java.net.SocketTimeoutException("3 s") }
        val d = db(); assertNull(d.find("0101")); assertEquals(4, Lookup.parseOrders(d.orders()!!.rows).size)
    }
}
