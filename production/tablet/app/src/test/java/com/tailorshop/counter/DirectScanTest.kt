package com.tailorshop.counter

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** The shop database beside Google: told with the same ID, never able to change what Google's answer does. Made-up data. */
class DirectScanTest {
    private fun run(direct: ((Finishes.Item, String) -> Unit)?, google: () -> JSONObject): Pair<Finishes.Item, List<JSONObject>> {
        val dir = Files.createTempDirectory("sofia-direct").toFile()
        try {
            File(dir, "finish-config.json").writeText("{url:'https://example.invalid',secret:'test-only',workers:[Tester]}")
            val sent = mutableListOf<JSONObject>()
            val f = Finishes(dir, poster = { _, b -> sent += JSONObject(b.toString()); if (b.optString("mode") == "addScan") google() else JSONObject("{ok:true}") }, direct = direct)
            val id = f.add("Tester", "12345", false)!!.scanId
            f.sync(id)
            return f.get(id)!! to sent
        } finally { dir.deleteRecursively() }
    }

    @Test fun toldBeforeGoogleWithTheSameScan() {
        val told = mutableListOf<Finishes.Item>(); val answers = mutableListOf<String>(); var first = false
        val (item, sent) = run({ i, a -> told += i; answers += a }) { first = told.size == 1; JSONObject("{ok:true,status:ACCEPTED}") }
        assertTrue(first)
        val google = sent.first { it.optString("mode") == "addScan" }.getJSONObject("scan"); val ours = DirectScan.scan(told.first())
        assertEquals(listOf("", "yes"), answers); assertEquals(1, told.map { it.scanId }.toSet().size)
        assertEquals(google.getString("scanId"), ours.getString("scanId"))
        assertEquals(google.getString("receipt"), ours.getString("receipt"))
        assertEquals(google.getString("workerId"), ours.getString("worker"))
        assertEquals(google.getString("scannedAt"), ours.getString("scannedAt"))
        assertEquals("ACCEPTED", item.scan)
    }

    @Test fun aBrokenDatabaseChangesNothing() {
        val (item, sent) = run({ _, _ -> throw IllegalStateException("down") }) { JSONObject("{ok:true,status:ACCEPTED}") }
        assertEquals("ACCEPTED", item.scan)
        assertEquals(1, sent.count { it.optString("mode") == "addScan" })
    }

    @Test fun googleStillDecides() {
        val a = mutableListOf<String>(); val keep: (Finishes.Item, String) -> Unit = { _, g -> a += g }
        assertEquals("the scan stays to be sent", "", run(keep) { JSONObject("{ok:false,retry:true}") }.first.scan)
        assertEquals(listOf(""), a); a.clear()
        assertEquals("REJECTED", run(keep) { JSONObject("{ok:true,status:REJECTED,reason:x}") }.first.scan)
        assertEquals(listOf("", "no"), a); a.clear()
        run(keep) { JSONObject("{ok:true,status:UNVERIFIED}") }
        assertEquals("not decided yet", listOf(""), a)
    }
}
