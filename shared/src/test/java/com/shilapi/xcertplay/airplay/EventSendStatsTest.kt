package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventSendStatsTest {
    @Test fun separatesLockWaitFromSocketWriteAndResetsEachWindow() {
        var now = 0L
        val stats = EventSendStats { now }
        stats.record(EventSendStats.Stage.LOCK_WAIT, 100_000_000)
        stats.record(EventSendStats.Stage.WRITE, 2_000_000)
        stats.record(EventSendStats.Stage.WRITE, 4_000_000)
        assertNull(stats.takeIfDue())
        now = 5_000_000_000
        val line = stats.takeIfDue()!!.format()
        assertTrue(line.contains("LOCK_WAITUs=100000/100000 n=1"))
        assertTrue(line.contains("WRITEUs=3000/4000 n=2"))
        now *= 2
        assertNull(stats.takeIfDue())
    }
    @Test fun detachedWindowRetainsAllFieldsAfterTheNextWindowIsRecorded() {
        var now = 0L
        val stats = EventSendStats { now }
        stats.record(EventSendStats.Stage.TRACE, 9_000)
        now = 5_000_000_000
        val first = stats.takeIfDue()!!
        stats.record(EventSendStats.Stage.TRACE, 7_000)
        now *= 2
        val second = stats.takeIfDue()!!
        // Format the first snapshot only after subsequent mutation/reset of the live counters.
        org.junit.Assert.assertEquals(
            "event send avg/max LOCK_WAITUs=0/0 n=0 ENCODEUs=0/0 n=0 TRACEUs=9/9 n=1 ENCRYPTUs=0/0 n=0 WRITEUs=0/0 n=0",
            first.format())
        assertTrue(second.format().contains("TRACEUs=7/7 n=1"))
        org.junit.Assert.assertEquals(first.format(), first.format())
    }
}
