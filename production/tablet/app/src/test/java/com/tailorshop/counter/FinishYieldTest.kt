package com.tailorshop.counter

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FinishYieldTest {
    @get:Rule val tmp=TemporaryFolder()
    @Test fun yieldingAfterAcceptancePersistsItAndRetainsExplicitSmsForLater() {
        val dir=tmp.newFolder()
        File(dir,"finish-config.json").writeText("""{"url":"https://fake.test","secret":"test","workers":["Andrei"]}""")
        val calls=mutableListOf<String>();var waiting=false
        val post:(String,JSONObject)->JSONObject={_,body->
            calls+=body.getString("mode")
            when(body.getString("mode")) {
                "addScan"->{waiting=true;JSONObject("""{"ok":true,"status":"ACCEPTED","workday":"2026-12-13"}""")}
                "scanStatus"->JSONObject("""{"ok":true,"status":"ACCEPTED","workday":"2026-12-13"}""")
                "pickup"->JSONObject("""{"ok":true,"state":"QUEUED"}""")
                else->error("unexpected request")
            }
        }
        val f=Finishes(dir,poster=post);val saved=f.add("Andrei","26316",true)!!
        f.sync(shouldYield={waiting})
        assertEquals(listOf("addScan"),calls)
        val reopened=Finishes(dir,poster=post)
        val item=reopened.get(saved.scanId)!!
        assertEquals("ACCEPTED",item.scan);assertTrue(item.sendSms);assertEquals(saved.smsId,item.smsId)
        waiting=false;reopened.sync()
        assertEquals(1,calls.count{it=="addScan"});assertEquals(1,calls.count{it=="pickup"})
        assertEquals(saved.scanId,reopened.all().single().scanId)
    }
}
