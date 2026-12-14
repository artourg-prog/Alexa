package com.tailorshop.counter

import org.junit.Assert.*
import org.junit.Test

class WorkPriorityTest {
    @Test fun twoWaitingPeopleBothGetTheirPriorityTurn() {
        val q=WorkPriority();val completed=mutableListOf<String>()
        q.request("A");q.request("B")
        q.run({id,yield->if(id!=null && !yield()) completed+=id},{})
        assertEquals(listOf("A","B"),completed)
        assertFalse(q.waiting())
    }
    @Test fun requestDuringHistoryPassIsLatchedAndRunsBeforePickups() {
        val q=WorkPriority();val calls=mutableListOf<String>()
        q.run({ id,yield ->
            if(id==null) {
                calls+="history first request"
                q.request("new work")
                assertTrue(yield()) // the history caller yields before its next HTTP request
            } else calls+=id
        }, { calls+="pickup" })
        assertEquals(listOf("history first request","new work","pickup"),calls)
        assertFalse(q.waiting())
    }

    @Test fun foregroundGoesFirstAndDuplicatePollingDoesNotResubmitIt() {
        val q=WorkPriority();val calls=mutableListOf<String>()
        q.request("A");q.request("A")
        q.run({id,_->
            calls+=id?:"history"
            if(id=="A") {q.request("A");q.request("B")}
        },{calls+="pickup"})
        assertEquals(listOf("A","B","history","pickup"),calls)
    }

    @Test fun workArrivingDuringPickupIsTakenWithoutWaitingForAnotherTimer() {
        val q=WorkPriority();val calls=mutableListOf<String>()
        q.run({id,_->calls+=id?:"history"},{yield->
            calls+="pickup first request";q.request("new work");assertTrue(yield())
        })
        assertEquals(listOf("history","pickup first request","new work"),calls)
    }

    @Test fun failureDoesNotKeepAnEntryPermanentlyInFlight() {
        val q=WorkPriority();q.request("A")
        runCatching {q.run({_,_->throw IllegalStateException("offline")},{})}
        q.request("A")
        assertTrue(q.waiting())
    }
}
